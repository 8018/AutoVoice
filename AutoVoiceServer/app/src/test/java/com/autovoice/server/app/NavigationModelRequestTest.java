package com.autovoice.server.app;

import com.autovoice.server.contracts.ToolExecutor.ToolProvider;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.skillmcp.*;
import static org.mockito.Mockito.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class NavigationModelRequestTest {
    @Test void pinnedAssemblyMatchesOriginalToolAndPromptBytes() throws Exception {
        var json = new ObjectMapper();
        var baseline = json.readTree(getClass().getResource("/navigation-facade-golden.json"));
        var original = json.treeToValue(baseline.get("tool"), FunctionTool.class);
        String prompt = "固定导航请求";
        var cfg = new SkillConfig("amap-maps", "map", "", "", "", "", "", true, 1);
        var platform = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(cfg); }
            @Override public String fetchSystemPrompt() { return prompt; }
            @Override public String fetchChatSystemPrompt() { return null; }
        };
        var builtin = DeepSeekLlmProvider.defaultTools();
        var legacy = new ArrayList<>(builtin);
        legacy.add(original);
        var session = mock(McpToolSession.class);
        when(session.scope()).thenReturn("llm");
        when(session.tools()).thenReturn(Map.of(
                "maps_geo", new FunctionTool("maps_geo", "", "{}"),
                "maps_text_search", new FunctionTool("maps_text_search", "", "{}")));
        try (var registry = new McpSkillRegistry(platform, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> session,
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)))) {
            registry.refresh();
            byte[] expected = capture(() -> legacy, prompt);
            assertTrue(json.readTree(expected).at("/messages/0/content").asText().startsWith(prompt));
            assertTrue(json.readTree(expected).path("tools").toString().contains("resolve_navigation"));
            assertArrayEquals(expected, capture(registry.requestTools("llm", builtin, ""), "wrong version"));
            assertTrue(registry.currentSnapshot().isIdle());
        }
    }

    private static byte[] capture(ToolProvider tools, String fallback) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"好的\"}}]}"));
            try (var model = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(new OkHttpClient()), "test", server.url("/").toString(),
                    (id, event) -> {}, tools, 5000, null, () -> fallback)) {
                model.chat("导航到虹桥机场", new SessionContext("test", "zh", Map.of())).get(5, TimeUnit.SECONDS);
                return server.takeRequest(5, TimeUnit.SECONDS).getBody().readByteArray();
            }
        }
    }
}
