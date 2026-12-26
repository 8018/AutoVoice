package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** Actual HTTP search adapter feeding actual facade: no fake reference resolver. */
class DeepSeekNearbyFacadeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REQUEST = "{\"destinations\":[\"博物馆\"],\"location\":\"121.475,31.228\"}";

    @Test void nearbySourcePlacesGoDirectlyToGeocodingWithoutUnscopedSecondSearch() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var result = JSON.readTree(f.facade.resolve(REQUEST));
            assertEquals(1, result.path("destinations").get(0).path("candidates").size());
            assertEquals(List.of("maps_around_search"), f.searchCalls);
            assertEquals(List.of("上海市 博物馆 地点 地址"), f.queries);
            assertEquals(List.of("maps_regeocode", "maps_geo"), f.mapCalls);
            assertEquals(2, f.server.getRequestCount());
            assertTrue(f.httpBodies.stream().noneMatch(body -> body.contains("121.475") || body.contains("31.228")));
        }
    }

    @Test void failedNearbySearchDoesNotRetryWithUnscopedTextSearch() throws Exception {
        try (Fixture f = new Fixture(true)) {
            assertThrows(ToolFailure.class, () -> f.facade.resolve(REQUEST));
            assertEquals(List.of("maps_around_search"), f.searchCalls);
            assertEquals(List.of("上海市 博物馆 地点 地址"), f.queries);
            assertEquals(List.of("maps_regeocode"), f.mapCalls);
            assertEquals(1, f.server.getRequestCount());
        }
    }

    @Test void repeatedNearbyRequestReusesDiscoveryButRechecksCurrentCityAndCoordinates() throws Exception {
        try (Fixture f = new Fixture(false)) {
            var first = JSON.readTree(f.facade.resolve(REQUEST));
            var second = JSON.readTree(f.facade.resolve(REQUEST));
            assertEquals(first, second);
            assertEquals(List.of("maps_around_search", "maps_around_search"), f.searchCalls);
            assertEquals(List.of("上海市 博物馆 地点 地址"), f.queries);
            assertEquals(List.of("maps_regeocode", "maps_geo", "maps_regeocode", "maps_geo"), f.mapCalls);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final List<String> queries = new CopyOnWriteArrayList<>();
        final List<String> httpBodies = new CopyOnWriteArrayList<>();
        final List<String> searchCalls = new ArrayList<>();
        final List<String> mapCalls = new ArrayList<>();
        final NavigationToolFacade facade;

        Fixture(boolean failure) throws Exception {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    try {
                        String body = request.getBody().readUtf8();
                        httpBodies.add(body);
                        if (request.getPath().endsWith("tools/search")) {
                            queries.add(JSON.readTree(body).path("query").asText());
                            if (failure) return new MockResponse().setResponseCode(429).setBody("quota");
                            return new MockResponse().setBody(JSON.writeValueAsString(Map.of("results", List.of(
                                    Map.of("url", "https://example.org/museum", "content", "上海市 上海博物馆 地址 上海市黄浦区人民大道201号")))));
                        }
                        String extracted = JSON.writeValueAsString(Map.of("pois", List.of(Map.of(
                                "name", "上海博物馆", "address", "上海市黄浦区人民大道201号", "city", "上海市", "sourceIndex", 0,
                                "evidenceQuote", "上海博物馆 地址 上海市黄浦区人民大道201号"))));
                        return new MockResponse().setBody(JSON.writeValueAsString(Map.of("choices", List.of(
                                Map.of("message", Map.of("content", extracted))))));
                    } catch (Exception error) { throw new RuntimeException(error); }
                }
            });
            server.start();
            var adapter = new DeepSeekPlaceSearch(new OkHttpClient(), "public-test-key", server.url("/v1/").toString(), Clock.systemUTC());
            java.util.function.BiFunction<String, String, String> maps = (name, args) -> {
                mapCalls.add(name);
                return switch (name) {
                    case "maps_regeocode" -> "{\"regeocode\":{\"addressComponent\":{\"city\":\"上海市\"}}}";
                    case "maps_geo" -> "{\"geocodes\":[{\"city\":\"上海市\",\"district\":\"黄浦区\",\"formatted_address\":\"上海市黄浦区人民大道201号\",\"level\":\"门址\",\"location\":\"121.475,31.228\"}]}";
                    default -> throw new AssertionError("unexpected map tool " + name);
                };
            };
            Map<String, FunctionTool> tools = new LinkedHashMap<>();
            String schema = "{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"location\":{\"type\":\"string\"},\"address\":{\"type\":\"string\"}}}";
            for (String name : List.of("maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo"))
                tools.put(name, new FunctionTool(name, name, schema));
            facade = new NavigationToolFacade(tools, (name, args) -> {
                if (name.equals("maps_around_search") || name.equals("maps_text_search")) {
                    searchCalls.add(name);
                    return adapter.search(StageGate.OPEN, name, args, maps);
                }
                return maps.apply(name, args);
            }, false);
        }
        @Override public void close() throws Exception { server.close(); }
    }
}
