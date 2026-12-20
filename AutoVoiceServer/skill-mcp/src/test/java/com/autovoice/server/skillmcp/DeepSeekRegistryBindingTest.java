package com.autovoice.server.skillmcp;

import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/** Real registry + facade + MCP session; only external search/map services are substituted. */
class DeepSeekRegistryBindingTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REQUEST = "{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}";
    private static final String PLACE = "{\"pois\":[{\"name\":\"北京南站\",\"address\":\"永外大街车站路12号\",\"city\":\"北京市\"}]}";
    private static final String GEO = "{\"geocodes\":[{\"formatted_address\":\"北京市北京南站\",\"city\":\"北京市\",\"location\":\"116.3785,39.8652\"}]}";

    @Test void configuredProviderUsesRealGeocoderAndOnlyOffersCandidates() throws Exception {
        AtomicInteger searches = new AtomicInteger();
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> {
            searches.incrementAndGet(); return PLACE;
        }, (name, args) -> name.equals("maps_geo") ? GEO : "{\"pois\":[]}")) {
            var result = JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST));
            assertEquals(1, searches.get(), "actual navigation must use configured search provider");
            assertEquals(List.of("maps_geo"), f.mapCalls);
            var candidate = candidates(result).get(0);
            assertEquals("北京南站", candidate.path("poiname").asText());
            assertEquals(39.8652, candidate.path("lat").asDouble());
            assertFalse(result.has("action"));
            assertFalse(result.has("navigate"));
        }
    }

    @Test void internalMapToolsCannotBeInvokedDirectlyOrViaSelector() throws Exception {
        List<String> searches = new CopyOnWriteArrayList<>();
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> {
            searches.add(name); return PLACE;
        }, (name, args) -> GEO)) {
            assertThrows(McpToolException.class, () -> f.registry.callTool("maps_text_search", "{}"));
            assertThrows(McpToolException.class, () -> f.registry.callTool("mcp_tools_execute",
                    "{\"name\":\"maps_around_search\",\"arguments\":{}}"));
            assertThrows(McpToolException.class, () -> f.registry.callTool("maps_geo", "{}"));
            assertTrue(searches.isEmpty());
            assertTrue(f.mapCalls.isEmpty());
        }
    }

    @Test void providerFailureNeverFallsBackToOriginalPoiSearch() throws Exception {
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> {
            throw new McpToolException("search unavailable");
        }, (name, args) -> GEO)) {
            assertThrows(McpToolException.class, () -> f.registry.callTool("resolve_navigation", REQUEST));
            assertTrue(f.mapCalls.isEmpty());
        }
    }

    @Test void missingGeocodeCoordinatesRemainUnresolved() throws Exception {
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> PLACE,
                (name, args) -> "{\"geocodes\":[]}")) {
            assertTrue(candidates(JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST))).isEmpty());
            assertEquals(List.of("maps_geo"), f.mapCalls);
        }
    }

    @Test void geocodeWrongCityAndInvalidCoordinatesCannotBecomeCandidates() throws Exception {
        for (String geo : List.of(
                "{\"geocodes\":[{\"city\":\"上海市\",\"location\":\"121.475,31.228\"}]}",
                "{\"geocodes\":[{\"city\":\"北京市\",\"location\":\"116,91\"}]}")) {
            try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> PLACE,
                    (name, args) -> geo)) {
                assertTrue(candidates(JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST))).isEmpty());
                assertEquals(List.of("maps_geo"), f.mapCalls);
            }
        }
    }

    @Test void nearbyGeocodedPlaceOutsideRadiusIsRejected() throws Exception {
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) ->
                "{\"pois\":[{\"name\":\"中国国家博物馆\",\"address\":\"东长安街16号\",\"city\":\"北京市\"}]}",
                (name, args) -> GEO)) {
            var result = JSON.readTree(f.registry.callTool("resolve_navigation",
                    "{\"destinations\":[\"博物馆\"],\"location\":\"121.475,31.228\"}"));
            assertTrue(candidates(result).isEmpty());
            assertTrue(f.mapCalls.contains("maps_geo"));
            assertFalse(f.mapCalls.contains("maps_text_search"));
            assertFalse(f.mapCalls.contains("maps_around_search"));
        }
    }

    @Test void legacyModeStillUsesOriginalPoiService() throws Exception {
        try (Fixture f = new Fixture("amap-maps", "llm", null, (name, args) ->
                "{\"pois\":[{\"name\":\"北京南站\",\"city\":\"北京市\",\"location\":\"116.3785,39.8652\"}]}")) {
            assertEquals(1, candidates(JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST))).size());
            assertEquals(List.of("maps_text_search"), f.mapCalls);
        }
    }

    @Test void chatAndOtherSkillScopesDoNotUseNavigationProvider() throws Exception {
        for (String[] scope : List.of(new String[]{"amap-maps", "chat"}, new String[]{"other-maps", "llm"})) {
            try (Fixture f = new Fixture(scope[0], scope[1], (gate, name, args, maps) -> {
                fail("provider must remain scoped to llm/amap-maps"); return "";
            }, (name, args) -> "original")) {
                assertEquals("original", f.registry.callTool(scope[1], "maps_text_search", "{}"));
                assertEquals("original", f.registry.callTool(scope[1], "mcp_tools_execute",
                        "{\"name\":\"maps_around_search\",\"arguments\":{}}"));
            }
        }
    }

    @Test void repeatedRequestsResolveFreshCandidatesWithoutLeakingPreviousSelection() throws Exception {
        AtomicInteger searches = new AtomicInteger();
        try (Fixture f = new Fixture("amap-maps", "llm", (gate, name, args, maps) -> {
            searches.incrementAndGet(); return PLACE;
        }, (name, args) -> GEO)) {
            var first = JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST));
            var next = JSON.readTree(f.registry.callTool("resolve_navigation", REQUEST));
            assertEquals(first, next);
            assertEquals(1, candidates(next).size());
            assertEquals(2, searches.get());
            assertEquals(List.of("maps_geo", "maps_geo"), f.mapCalls);
        }
    }

    private static JsonNode candidates(JsonNode result) { return result.path("destinations").get(0).path("candidates"); }

    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final List<String> mapCalls = new CopyOnWriteArrayList<>();
        final McpSkillRegistry registry;

        Fixture(String skillId, String scope, NavigationCapability.PlaceSearch provider,
                BiFunction<String, String, String> mapResponse) throws Exception {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    if ("GET".equals(request.getMethod())) return new MockResponse().setResponseCode(405);
                    if ("DELETE".equals(request.getMethod())) return new MockResponse().setResponseCode(200);
                    try {
                        var req = JSON.readTree(request.getBody().readUtf8());
                        var result = JSON.createObjectNode();
                        switch (req.path("method").asText()) {
                            case "initialize" -> {
                                result.put("protocolVersion", "2025-11-25");
                                result.putObject("capabilities").putObject("tools");
                                result.putObject("serverInfo").put("name", "public-map-fixture").put("version", "1");
                            }
                            case "notifications/initialized" -> { return new MockResponse().setResponseCode(202); }
                            case "tools/list" -> {
                                var tools = result.putArray("tools");
                                for (String name : List.of("maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo")) {
                                    var tool = tools.addObject().put("name", name).put("description", name);
                                    var schema = tool.putObject("inputSchema").put("type", "object").putObject("properties");
                                    for (String field : List.of("keywords", "city", "address", "location")) schema.putObject(field).put("type", "string");
                                    schema.putObject("radius").put("type", "integer");
                                }
                            }
                            case "tools/call" -> {
                                String name = req.path("params").path("name").asText();
                                mapCalls.add(name);
                                result.putArray("content").addObject().put("type", "text").put("text",
                                        mapResponse.apply(name, req.path("params").path("arguments").toString()));
                                result.put("isError", false);
                            }
                            default -> throw new IllegalStateException("unexpected MCP method");
                        }
                        var rpc = JSON.createObjectNode().put("jsonrpc", "2.0");
                        rpc.set("id", req.get("id")); rpc.set("result", result);
                        return new MockResponse().setHeader("Content-Type", "application/json")
                                .setHeader("MCP-Session-Id", "public-test").setBody(rpc.toString());
                    } catch (Exception error) { throw new RuntimeException(error); }
                }
            });
            server.start();
            String selections = "[" + String.join(",", List.of("maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo")
                    .stream().map(name -> "{\"name\":\"" + name + "\",\"enabled\":true,\"readOnly\":true}").toList()) + "]";
            var cfg = new SkillConfig(skillId, "maps", "public test", scope, server.url("/mcp").toString(),
                    "", "", selections, true, 1L);
            var platform = new SkillPlatformClient(new OkHttpClient(), "", "") {
                @Override public List<SkillConfig> fetchEnabled() { return List.of(cfg); }
                @Override public String fetchSystemPrompt() { return null; }
                @Override public String fetchChatSystemPrompt() { return null; }
            };
            registry = new McpSkillRegistry(platform, new DirectToolInjector(), new SystemPromptStore(),
                    new ChatSystemPromptStore(), 60_000, 5_000, (config, timeout) -> {
                        try { return McpToolSession.connect(config, timeout); }
                        catch (Exception error) { throw new RuntimeException(error); }
                    }, List.of(new NavigationCapability(provider, NavigationSearchPolicy.DEFAULT)));
            registry.refresh();
        }
        @Override public void close() throws Exception { registry.close(); server.close(); }
    }
}
