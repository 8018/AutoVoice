package com.autovoice.server.evaluation;
import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.businesscatalog.VehicleAgentTools;

import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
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
                List.of(source), List.of(new RuntimeManifest.Source("chat-test", 2, "chat", List.of(), List.of(), true)),
                List.of(skill), List.of(route), List.of(grant),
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
        var run = new Run<JsonNode>("run-1", "W01", "candidate", manifest, PROMPT, "我明天去杭州，出门得带伞吗？",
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
        var run = new Run<JsonNode>("run-2", "W01", "candidate", manifest, PROMPT, "我明天去杭州，出门得带伞吗？",
                JSON.createObjectNode(), JSON.createArrayNode(), "replay", JSON.createArrayNode(),
                "2026-12-15T00:00:00Z", turns, Set.of(), Set.of(), 0);
        var result = new EvaluationRunner(BUILD, "token", "", "", "", new OkHttpClient()).run(run);
        assertEquals("failed", result.status(), result.toString());
        assertTrue(result.events().stream().noneMatch(e -> e.kind().equals("source")),
                result.events().toString());
    }

    @Test void customRangeSkillReusesAmapReadOnlyToolInIsolatedWorkerWithNavigationCapabilityActive() throws Exception {
        var around = new FunctionTool("maps_around_search", "周边搜索", SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY);
        var geo = new FunctionTool("maps_geo", "地理编码", SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY);
        var source = new RuntimeManifest.Source("amap-maps", 1, "llm", List.of("navigation"),
                List.of(around, geo), true);
        var navBinding = new RuntimeManifest.Binding("amap-maps", "llm", "navigation", "resolve_navigation",
                "active", List.of(), List.of("maps_around_search", "maps_geo", "maps_regeocode",
                "maps_search_detail", "maps_text_search"));
        var skill = new RuntimeManifest.Skill("amap-poi", 1, "poi_qa", "周边美食问答", "用简短口语推荐周边美食。",
                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_around_search", 1)), false,
                new SkillRouter.RoutingSpec(List.of("有什么好吃的", "推荐美食"), List.of("做法"), true));
        var route = new RuntimeManifest.SkillRoute("poi_qa", "amap-poi", 1);
        var grant = new RuntimeManifest.SkillGrant("amap-poi", "poi_qa",
                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_around_search", 1)));
        var policy = JSON.convertValue(NavigationSearchPolicy.DEFAULT,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Integer>>() {});
        var manifest = RuntimeManifest.create("eval-instance", BUILD, 1, 1, "ok", PROMPT, "",
                List.of(source), List.of(), List.of(skill), List.of(route), List.of(grant),
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT).descriptor()),
                List.of(navBinding), "amap", policy, DeepSeekLlmProvider.MODEL, 1, "rel-poi-1");

        var fixtures = JSON.valueToTree(List.of(Map.of("source", "amap-maps", "name", "maps_around_search",
                "arguments", Map.of("city", "杭州"), "result", Map.of("pois", List.of("楼外楼")))));
        var turns = JSON.createArrayNode()
                .add(call("maps_around_search", Map.of("city", "杭州")))
                .add(answer("西湖边推荐楼外楼"));
        var run = new Run<JsonNode>("run-poi", "P01", "candidate", manifest, PROMPT, "西湖边有什么好吃的？",
                JSON.createObjectNode(), JSON.createArrayNode(), "replay", fixtures,
                "2026-12-15T00:00:00Z", turns, Set.of(), Set.of(), 0);
        var result = new EvaluationRunner(BUILD, "token", "", "", "", new OkHttpClient()).run(run);
        assertEquals("ok", result.status(), result.toString());
        assertEquals("西湖边推荐楼外楼", result.reply().path("text").asText());
        var sourceEvents = result.events().stream().filter(e -> e.kind().equals("source")).toList();
        assertEquals(1, sourceEvents.size());
        assertEquals("maps_around_search", sourceEvents.getFirst().name());
        var modelEvent = result.events().stream().filter(e -> e.kind().equals("model")).findFirst().orElseThrow();
        var tools = new ArrayList<String>();
        modelEvent.data().path("tools").forEach(t -> tools.add(t.asText()));
        assertEquals(List.of("maps_around_search"), tools);
    }

    @Test void configurableCarControlSkillProducesValidatedWindowActionInIsolatedWorker() throws Exception {
        var vehicleSource = DeviceActionCatalog.vehicleSource();
        var skill = new RuntimeManifest.Skill("car-control", 1, "car_control", "车控（车窗）",
                "仅当用户明确要求打开或关闭车窗时调用 car_control。",
                List.of(new RuntimeManifest.SkillTool(DeviceActionCatalog.VEHICLE_SOURCE_ID,
                        VehicleAgentTools.CAR_CONTROL, 1)), false,
                new SkillRouter.RoutingSpec(List.of("车窗", "开窗", "关窗"), List.of("空调"), false));
        var route = new RuntimeManifest.SkillRoute("car_control", "car-control", 1);
        var grant = new RuntimeManifest.SkillGrant("car-control", "car_control",
                List.of(new RuntimeManifest.SkillTool(DeviceActionCatalog.VEHICLE_SOURCE_ID,
                        VehicleAgentTools.CAR_CONTROL, 1)));
        var policy = JSON.convertValue(NavigationSearchPolicy.DEFAULT,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Integer>>() {});
        var manifest = RuntimeManifest.create("eval-instance", BUILD, 1, 1, "ok", PROMPT, "",
                List.of(vehicleSource), List.of(), List.of(skill), List.of(route), List.of(grant),
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT).descriptor()),
                List.of(), "amap", policy, DeepSeekLlmProvider.MODEL, 1, "rel-car-1");

        var turns = JSON.createArrayNode()
                .add(call("car_control", Map.of("domain", "window", "action", "power_on")));
        var run = new Run<JsonNode>("run-car", "C01", "candidate", manifest, PROMPT, "打开车窗",
                JSON.createObjectNode(), JSON.createArrayNode(), "replay", JSON.createArrayNode(),
                "2026-12-15T00:00:00Z", turns, Set.of(), Set.of(), 0);
        var result = new EvaluationRunner(BUILD, "token", "", "", "", new OkHttpClient()).run(run);
        assertEquals("ok", result.status(), result.toString());
        assertEquals("window", result.reply().path("intent").path("domain").asText());
        assertEquals("power_on", result.reply().path("intent").path("intent").asText());
        var modelEvent = result.events().stream().filter(e -> e.kind().equals("model")).findFirst().orElseThrow();
        var tools = new ArrayList<String>();
        modelEvent.data().path("tools").forEach(t -> tools.add(t.asText()));
        assertEquals(List.of("car_control"), tools);
    }

    @Test void tracedRequestPreservesViewTemperatureAndRelease() {
        var run = ReactBaselineTest.script(ReactBaselineTest.RAIN,ReactBaselineTest.F0,List.of(),
                ReactBaselineTest.message("回答"));
        var trace = new EvaluationTrace(run);
        var view = org.mockito.Mockito.mock(com.autovoice.server.agentloop.ReadTurn.class);
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var provider = new com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider() {
            public List<FunctionTool> enabledTools() { return List.of(); }
            @Override public Request open(com.autovoice.server.contracts.tools.ToolExecutor executor,
                    java.util.function.Supplier<String> prompt, FunctionTool.ToolCapability.Invocation invocation,
                    String input, SessionContext ctx) {
                return new Request(enabledTools(),new ReadTurn.Scoped(executor,view),prompt.get(),count::incrementAndGet,0.0);
            }
        };
        try (var wrapped = trace.trace(provider).open((n,a) -> "",() -> PROMPT)) {
            assertSame(view,ReadTurn.from(wrapped).orElseThrow());
            assertEquals(0.0,wrapped.temperature());
            assertEquals(PROMPT,wrapped.prompt());
            assertEquals(0,count.get());
        }
        assertEquals(1,count.get());
    }

    @Test void liveApprovalIsServerOwnedAndNeverImpliedByReplayOrDownstreamFlags() {
        var env = new org.springframework.mock.env.MockEnvironment();
        var clock = java.time.Clock.systemUTC();
        var disabled = com.autovoice.server.app.BusinessToolAssembly.ReadSettings.from(env).policy(clock,false);
        assertEquals("off",disabled.verification());
        assertFalse(disabled.independentReads() || disabled.weekdayCondition());
        env.setProperty("react.verification","enforce");
        env.setProperty("react.weekday-condition","true");
        var settings = com.autovoice.server.app.BusinessToolAssembly.ReadSettings.from(env);
        assertFalse(settings.policy(clock,true).weekdayCondition());
        assertTrue(settings.policy(clock,false).approved().isEmpty());
        assertEquals(2,settings.policy(clock,true).approved().size());
        env.setProperty("react.approved[0].id","approved");
        env.setProperty("react.approved[0].revision","3");
        env.setProperty("react.approved[0].tool","maps_weather");
        env.setProperty("react.approved[0].tool-revision","2");
        var live = com.autovoice.server.app.BusinessToolAssembly.ReadSettings.from(env).policy(clock,false);
        assertEquals(live,com.autovoice.server.app.BusinessToolAssembly.ReadSettings.from(env).policy(clock,true));
        assertEquals(Set.of(new com.autovoice.server.skillmcp.ReadPolicy.Source("approved",3,"maps_weather",2)),
                live.approved());
    }
}
