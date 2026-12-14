package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.*;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RequestSnapshotTest {
    private static final String ARGS = "{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}";
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"}}}";

    private static SkillConfig config(String id, List<String> declared) {
        return new SkillConfig(id, "map", "", "llm", "https://example.invalid", "", "", "[]", true, 1, declared);
    }

    private static McpSkillRegistry registry(SkillConfig cfg, NavigationCapability.PlaceSearch search) {
        var version = new AtomicInteger();
        var platform = new SkillPlatformClient(new OkHttpClient(), "", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(cfg); }
            @Override public String fetchSystemPrompt() { return "prompt-" + version.get(); }
            @Override public String fetchChatSystemPrompt() { return "chat-" + version.get(); }
        };
        return new McpSkillRegistry(platform, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (source, timeout) -> {
                    String tool = "public_" + version.incrementAndGet();
                    return new McpToolSession(source, null, Map.of(
                            tool, new FunctionTool(tool, "", SCHEMA),
                            "maps_geo", new FunctionTool("maps_geo", "", SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY),
                            "maps_text_search", new FunctionTool("maps_text_search", "", SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY)));
                }, List.of(new NavigationCapability(search, NavigationSearchPolicy.DEFAULT)));
    }

    @Test void requestKeepsItsPromptCatalogAndSelectorAcrossRefresh() {
        try (var reg = registry(config("custom", List.of("navigation")), null)) {
            reg.refresh();
            var provider = reg.requestTools("llm", List.of(), "");
            var old = reg.currentSnapshot();
            try (var request = provider.open(null, null);
                 var chat = reg.requestTools("chat", List.of(), "").open(null, null)) {
                reg.refresh();
                assertEquals("prompt-1", request.prompt());
                assertEquals("chat-1", chat.prompt());
                assertEquals(List.of("public_1", "resolve_navigation"), request.tools().stream().map(FunctionTool::name).toList());
                assertTrue(request.executor().execute("mcp_tools_get", "{}").contains("public_1"));
                assertFalse(request.executor().execute("mcp_tools_get", "{}").contains("maps_geo"));
                assertThrows(McpToolException.class, () -> chat.executor().execute("resolve_navigation", ARGS));
                try (var next = provider.open(null, null)) {
                    assertEquals("prompt-2", next.prompt());
                    assertTrue(next.executor().execute("mcp_tools_get", "{}").contains("public_2"));
                }
                assertFalse(old.sessions().get("custom").isClosed());
            }
            assertTrue(old.sessions().get("custom").isClosed());
            assertThrows(IllegalStateException.class, old::acquire);
        }
    }

    @Test void cancellationDoesNotCloseAnInFlightSelectorWorker() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var reg = registry(config("amap-maps", null), (name, args, maps) -> {
            started.countDown();
            try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return "{\"pois\":[]}";
        })) {
            reg.refresh();
            var old = reg.currentSnapshot();
            var session = old.sessions().get("amap-maps");
            var request = reg.requestTools("llm", List.of(), "").open(null, null);
            var work = CompletableFuture.supplyAsync(() -> request.executor().execute("mcp_tools_execute",
                    "{\"name\":\"resolve_navigation\",\"arguments\":" + ARGS + "}"));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                reg.refresh();
                request.close();
                request.close();
                assertEquals(1, old.activeLeases());
                assertFalse(session.isClosed());
                assertThrows(IllegalStateException.class, () -> request.executor().execute("resolve_navigation", ARGS));
            } finally { finish.countDown(); request.close(); }
            work.get(5, TimeUnit.SECONDS);
            assertTrue(session.isClosed());
            assertTrue(old.isIdle());
        }
    }

    @Test void explicitEmptyDeclarationDisablesLegacyInference() {
        try (var reg = registry(config("amap-maps", List.of()), null)) {
            reg.refresh();
            assertTrue(reg.enabledToolSpecs().stream().anyMatch(t -> t.name().equals("maps_geo")));
            assertThrows(McpToolException.class, () -> reg.callTool("resolve_navigation", ARGS));
        }
    }
}
