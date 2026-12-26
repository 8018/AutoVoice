package com.autovoice.server.app;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.*;

class SkillRuntimePlatformControllerTest {
    @Test void runtimeManifestProjectsPlatformReleaseFieldsAndPrompts() {
        var schema = "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}";
        var tool = new FunctionTool("maps_weather", "查询天气", schema, ToolExecutionTraits.INDEPENDENT_QUERY);
        var source = new RuntimeManifest.Source("weather-src", 1, "llm", List.of(),
                List.of(tool), true);
        var skill = new RuntimeManifest.Skill("umbrella", 2, "weather", "出门带伞建议", "按目的地查天气",
                List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1)), false);
        var route = new RuntimeManifest.SkillRoute("weather", "umbrella", 2);
        var grant = new RuntimeManifest.SkillGrant("umbrella", "weather",
                List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1)));
        var row = new SkillConfig("weather-src", "天气", "", "llm", "http://unused",
                "", "", "[]", true, 1, List.of(), "rel-8");
        var config = new PlatformConfig("rel-8", 8, "a".repeat(64), "rel-7", List.of("b".repeat(64)),
                "业务基础提示词", "闲聊基础提示词", List.of(source), List.of(), List.of(skill),
                List.of(route), List.of(grant), List.of("revoked-src"),
                Map.of("weather-src/maps_weather", 1L), Map.of("weather-src", 1L),
                Map.of("revoked-src", 1L), Map.of("weather-src", row.fingerprint("rel-8")));
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(row);
            }
            @Override public PlatformConfig fetchPlatformConfig() { return config; }
            @Override public String fetchSystemPrompt() { return "legacy"; }
            @Override public String fetchChatSystemPrompt() { return "legacy chat"; }
        };
        var session = McpToolSession.replay(row, Map.of("maps_weather", tool), (n, a) -> fail(n));
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> session,
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)))) {
            registry.refresh();
            assertEquals("ok", registry.runtimeState().status());
            var controller = new SkillRuntimeController(registry, "token", "gw-east", "b".repeat(64),
                    "amap", NavigationSearchPolicy.DEFAULT);
            var request = new MockHttpServletRequest();
            request.addHeader("X-Skill-Service-Token", "token");
            var manifest = controller.get(request).getBody();
            assertNotNull(manifest);
            assertTrue(manifest.intact());
            assertEquals(8, manifest.releaseSeq());
            assertEquals("rel-8", manifest.releaseId());
            assertTrue(manifest.validAllHashes("业务基础提示词", "闲聊基础提示词"));
            assertEquals(List.of(skill), manifest.skills());
            assertEquals(List.of(route), manifest.routes());
            assertEquals(List.of(grant), manifest.grants());
            assertEquals(1, manifest.sources().size());
            assertEquals(List.of(tool), manifest.sources().getFirst().tools());
            assertTrue(manifest.capabilities().stream().anyMatch(c -> c.name().equals("navigation")));
            assertFalse(manifest.toString().contains("revoked-src"));
        }
    }
}
