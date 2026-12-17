package com.autovoice.server.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.EvaluationContract.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

/** Workspace/evaluation share one assembler and the isolated worker enforces the same grant. */
class PlatformEvaluationParityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BUILD = "b".repeat(64);
    private static final String PROMPT = "业务基础提示词";
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}";

    private static RuntimeManifest manifest() {
        var maps = new FunctionTool("maps_weather", "查询天气", SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY);
        var source = new RuntimeManifest.Source("weather-src", 1, "llm", List.of(), List.of(maps), true);
        var skill = new RuntimeManifest.Skill("umbrella", 1, "weather", "出门带伞建议", "按目的地查一次天气，遇雨提醒带伞。",
                List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1)), false);
        var route = new RuntimeManifest.SkillRoute("weather", "umbrella", 1);
        var grant = new RuntimeManifest.SkillGrant("umbrella", "weather",
                List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1)));
        var policy = JSON.convertValue(NavigationSearchPolicy.DEFAULT,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Integer>>() {});
        return RuntimeManifest.create("eval-instance", BUILD, 1, 1, "ok", PROMPT, "",
                List.of(source), List.of(), List.of(skill), List.of(route), List.of(grant),
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT).descriptor()),
                List.of(), "amap", policy, DeepSeekLlmProvider.MODEL, 1, "rel-1");
    }

    private static JsonNode call(String name, Object args) throws Exception {
        return JSON.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant",
                "tool_calls", List.of(Map.of("id", "t", "type", "function", "function", Map.of(
                        "name", name, "arguments", JSON.writeValueAsString(args)))))))));
    }

    private static JsonNode answer(String text) {
        return JSON.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", text)))));
    }

    @Test void weatherSkillReplayUsesTheSameGrantInIsolatedWorker() throws Exception {
        var manifest = manifest();
        var fixtures = JSON.valueToTree(List.of(Map.of("source", "weather-src", "name", "maps_weather",
                "arguments", Map.of("city", "杭州"), "result", Map.of("weather", "小雨"))));
        var turns = JSON.createArrayNode().add(call("maps_weather", Map.of("city", "杭州"))).add(answer("杭州有小雨，建议带伞"));
        var run = new Run("run-1", "W01", "candidate", manifest, PROMPT, "我明天去杭州，出门得带伞吗？",
                JSON.createObjectNode(), JSON.createArrayNode(), "replay", fixtures,
                "2026-12-15T00:00:00Z", turns, Set.of("web_search"), Set.of(), 0);
        var result = new EvaluationRunner(BUILD, "token", "", "", "", new OkHttpClient()).run(run);
        assertEquals("ok", result.status(), result.toString());
        assertEquals(manifest.contentHash(), result.contentHash());
        assertEquals(2, result.requestHashes().size());
        var sourceEvents = result.events().stream().filter(e -> e.kind().equals("source")).toList();
        assertEquals(1, sourceEvents.size());
        assertEquals("maps_weather", sourceEvents.getFirst().name());
        assertEquals("ok", sourceEvents.getFirst().data().path("status").asText());
        assertEquals("杭州有小雨，建议带伞", result.reply().path("text").asText());
        var modelEvent = result.events().stream().filter(e -> e.kind().equals("model")).findFirst().orElseThrow();
        var tools = new ArrayList<String>();
        modelEvent.data().path("tools").forEach(t -> tools.add(t.asText()));
        assertEquals(List.of("maps_weather"), tools);
    }

    @Test void forgedUndeclaredToolInPlatformManifestIsRejectedBeforeSourceCall() throws Exception {
        var manifest = manifest();
        var turns = JSON.createArrayNode().add(call("mcp_tools_execute", Map.of("name", "maps_weather",
                "arguments", Map.of("city", "杭州")))).add(answer("杭州有小雨"));
        var run = new Run("run-2", "W01", "candidate", manifest, PROMPT, "我明天去杭州，出门得带伞吗？",
                JSON.createObjectNode(), JSON.createArrayNode(), "replay", JSON.createArrayNode(),
                "2026-12-15T00:00:00Z", turns, Set.of(), Set.of(), 0);
        var result = new EvaluationRunner(BUILD, "token", "", "", "", new OkHttpClient()).run(run);
        assertEquals("failed", result.status(), result.toString());
        assertTrue(result.events().stream().noneMatch(e -> e.kind().equals("source")),
                result.events().toString());
    }
}
