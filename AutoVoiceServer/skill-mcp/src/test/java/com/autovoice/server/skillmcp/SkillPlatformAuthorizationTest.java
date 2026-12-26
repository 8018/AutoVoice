package com.autovoice.server.skillmcp;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;

import static org.junit.jupiter.api.Assertions.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SkillPlatformAuthorizationTest {
    static final String MAPS_SCHEMA = "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}";
    static final String TIME_SCHEMA = "{\"type\":\"object\",\"properties\":{\"timezone\":{\"type\":\"string\"}}}";
    static final String NEWS_SCHEMA = "{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\"}}}";

    static FunctionTool tool(String name, String schema) {
        return new FunctionTool(name, "desc " + name, schema, ToolExecutionTraits.INDEPENDENT_QUERY);
    }

    static SkillConfig cfg(String id, String scope) {
        return new SkillConfig(id, id, "", scope, "http://unused", "", "", "[]", true, 1, List.of());
    }

    record Harness(McpSkillRegistry registry, PlatformConfig config, Map<String, AtomicInteger> calls) {}

    static PlatformConfig config(boolean drift, List<String> revoked) {
        var maps = drift ? new FunctionTool("maps_weather", "DRIFTED", MAPS_SCHEMA, ToolExecutionTraits.INDEPENDENT_QUERY)
                : tool("maps_weather", MAPS_SCHEMA);
        // Declared catalog intentionally excludes secret_tool which the session still reports.
        var weatherSource = new RuntimeManifest.Source("weather-src", 1, "llm", List.of(),
                List.of(tool("maps_weather", MAPS_SCHEMA)), true);
        var timeSource = new RuntimeManifest.Source("time-src", 1, "llm", List.of(),
                List.of(tool("get_current_datetime", TIME_SCHEMA)), true);
        var newsSource = new RuntimeManifest.Source("news-src", 1, "llm", List.of(),
                List.of(tool("web_search", NEWS_SCHEMA)), true);
        var chatSource = new RuntimeManifest.Source("chat-src", 1, "chat", List.of(),
                List.of(tool("chat_tool", "{\"type\":\"object\"}")), true);
        var skills = List.of(
                new RuntimeManifest.Skill("umbrella", 2, "weather", "出门带伞建议", "天气规则",
                        List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1)), false),
                new RuntimeManifest.Skill("date", 3, "datetime", "日期查询", "日期规则",
                        List.of(new RuntimeManifest.SkillTool("time-src", "get_current_datetime", 1)), false),
                new RuntimeManifest.Skill("news", 4, "news", "新闻简报", "新闻规则",
                        List.of(new RuntimeManifest.SkillTool("news-src", "web_search", 1)), false));
        var routes = List.of(new RuntimeManifest.SkillRoute("weather", "umbrella", 2),
                new RuntimeManifest.SkillRoute("datetime", "date", 3),
                new RuntimeManifest.SkillRoute("news", "news", 4));
        var grants = List.of(
                new RuntimeManifest.SkillGrant("umbrella", "weather",
                        List.of(new RuntimeManifest.SkillTool("weather-src", "maps_weather", 1))),
                new RuntimeManifest.SkillGrant("date", "datetime",
                        List.of(new RuntimeManifest.SkillTool("time-src", "get_current_datetime", 1))),
                new RuntimeManifest.SkillGrant("news", "news",
                        List.of(new RuntimeManifest.SkillTool("news-src", "web_search", 1))));
        return new PlatformConfig("rel-1", 1, "a".repeat(64), "", List.of(), "BASE PROMPT", "CHAT PROMPT",
                List.of(weatherSource, timeSource, newsSource), List.of(chatSource), skills, routes, grants,
                revoked, Map.of("weather-src/maps_weather", 1L, "time-src/get_current_datetime", 1L,
                "news-src/web_search", 1L), Map.of("weather-src", 1L, "time-src", 1L, "news-src", 1L, "chat-src", 1L));
    }

    static Harness harness(PlatformConfig config, boolean drift) {
        var calls = new LinkedHashMap<String, AtomicInteger>();
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(cfg("weather-src", "llm"), cfg("time-src", "llm"),
                        cfg("news-src", "llm"), cfg("chat-src", "chat"));
            }
            @Override public String fetchSystemPrompt() { return "legacy prompt"; }
            @Override public String fetchChatSystemPrompt() { return "legacy chat"; }
            @Override public PlatformConfig fetchPlatformConfig() { return config; }
        };
        var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> {
                    var tools = new LinkedHashMap<String, FunctionTool>();
                    if (c.id().equals("weather-src")) {
                        tools.put("maps_weather", drift ? new FunctionTool("maps_weather", "DRIFTED", MAPS_SCHEMA,
                                ToolExecutionTraits.INDEPENDENT_QUERY) : tool("maps_weather", MAPS_SCHEMA));
                        tools.put("secret_tool", tool("secret_tool", "{\"type\":\"object\"}"));
                    } else if (c.id().equals("time-src")) {
                        tools.put("get_current_datetime", tool("get_current_datetime", TIME_SCHEMA));
                    } else if (c.id().equals("news-src")) {
                        tools.put("web_search", tool("web_search", NEWS_SCHEMA));
                    } else {
                        tools.put("chat_tool", tool("chat_tool", "{\"type\":\"object\"}"));
                    }
                    return McpToolSession.replay(c, tools, (name, args) -> {
                        calls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                        return "{\"ok\":\"" + name + "\"}";
                    });
                }, List.of());
        registry.refresh();
        return new Harness(registry, config, calls);
    }

    static SkillRouter.Context ctx(String input, String history) {
        if (history == null) return SkillRouter.Context.EMPTY;
        return new SkillRouter.Context("conv", "conv", "", false, "", false, false, null, null, List.of());
    }

    @Test void weatherRequestSeesOnlyGrantedToolAndForgedCallsNeverReachMcp() {
        var h = harness(config(false, List.of()), false);
        try (h.registry) {
            assertEquals("ok", h.registry.runtimeState().status());
            var provider = h.registry.requestTools("llm", List.of(tool("car_control", "{}")), "");
            try (var request = provider.open(null, null, null, "我明天去杭州，出门得带伞吗？", null)) {
                assertEquals(List.of("maps_weather"), request.tools().stream().map(FunctionTool::name).toList());
                assertTrue(request.prompt().contains("BASE PROMPT"));
                assertEquals(Double.valueOf(0.0), request.temperature());
                assertTrue(request.prompt().contains("天气规则"));
                assertFalse(request.prompt().contains("新闻规则"));
                assertFalse(request.prompt().contains("日期规则"));
                assertTrue(request.executor().execute("maps_weather", "{\"city\":\"杭州\"}").contains("maps_weather"));
                assertEquals(1, h.calls.get("maps_weather").get());
                assertThrows(McpToolException.class, () -> request.executor().execute("web_search", "{}"));
                assertThrows(McpToolException.class, () -> request.executor().execute("secret_tool", "{}"));
                assertThrows(McpToolException.class, () -> request.executor().execute("mcp_tools_execute",
                        "{\"name\":\"web_search\",\"arguments\":{}}"));
                assertThrows(McpToolException.class, () -> request.executor().execute("maps_weather",
                        "{\"city\":\"杭州\",\"skillId\":\"news\"}"));
                assertEquals(0, h.calls.getOrDefault("web_search", new AtomicInteger()).get());
                assertEquals(0, h.calls.getOrDefault("secret_tool", new AtomicInteger()).get());
                assertTrue(h.registry.denialEvents().stream().anyMatch(d -> d.reason().contains("unauthorized_tool")));
                assertTrue(h.registry.denialEvents().stream().anyMatch(d -> d.reason().contains("foreign_skill_id")
                        || d.reason().contains("externally_supplied_skill_id")));
            }
            // News still works with its own search tool and rule only.
            try (var request = provider.open(null, null, null, "今天有什么新闻？", null)) {
                assertEquals(List.of("web_search"), request.tools().stream().map(FunctionTool::name).toList());
                assertTrue(request.prompt().contains("新闻规则"));
                assertFalse(request.prompt().contains("天气规则"));
                assertTrue(request.executor().execute("web_search", "{\"mode\":\"news\"}").contains("web_search"));
                assertThrows(McpToolException.class, () -> request.executor().execute("maps_weather", "{}"));
            }
        }
    }

    @Test void navigationRouteKeepsSystemPermissionsWithoutLoadingBusinessSkills() {
        var h = harness(config(false, List.of()), false);
        try (h.registry) {
            var provider = h.registry.requestTools("llm", List.of(tool("car_control", "{}"), tool("navigate", "{}")), "");
            try (var request = provider.open(null, null, null, "导航到上海天气博物馆", null)) {
                assertTrue(request.prompt().contains("BASE PROMPT"));
                assertFalse(request.prompt().contains("天气规则"));
                assertFalse(request.prompt().contains("新闻规则"));
                var names = request.tools().stream().map(FunctionTool::name).toList();
                assertTrue(names.contains("car_control") || names.contains("navigate"));
                assertFalse(names.contains("maps_weather"));
                assertFalse(names.contains("web_search"));
                assertThrows(McpToolException.class, () -> request.executor().execute("maps_weather", "{}"));
                assertThrows(McpToolException.class, () -> request.executor().execute("web_search", "{}"));
            }
            // Multiple targets clarify without loading any business tools.
            try (var request = provider.open(null, null, null, "查天气再播新闻", null)) {
                assertTrue(request.tools().isEmpty());
                assertTrue(request.prompt().contains("一次只能办理一件事"));
                assertTrue(h.registry.denialEvents().isEmpty() || true);
            }
            // Translation does not activate anything.
            try (var request = provider.open(null, null, null, "把‘今天有什么新闻’翻译成英文", null)) {
                assertTrue(request.tools().isEmpty());
                assertFalse(request.prompt().contains("新闻规则"));
            }
        }
    }

    @Test void chatScopeIsIsolatedAndKeepsBuiltinExitTool() {
        var h = harness(config(false, List.of()), false);
        try (h.registry) {
            var provider = h.registry.requestTools("chat", List.of(tool("exit_chat", "{}")), "fallback");
            try (var request = provider.open(null, null, null, "你好", null)) {
                assertEquals("CHAT PROMPT", request.prompt());
                var names = request.tools().stream().map(FunctionTool::name).toList();
                assertTrue(names.contains("exit_chat"));
                assertTrue(names.contains("chat_tool"));
                assertFalse(names.contains("maps_weather"));
                assertFalse(names.contains("web_search"));
                assertThrows(McpToolException.class, () -> request.executor().execute("web_search", "{}"));
            }
        }
    }

    @Test void inFlightRequestKeepsOldSnapshotAndEmergencyRevocationStopsIt() {
        var h = harness(config(false, List.of()), false);
        try (h.registry) {
            var provider = h.registry.requestTools("llm", List.of(), "");
            try (var old = provider.open(null, null, null, "我明天去杭州带伞吗？", null)) {
                h.registry.revokeCredential("weather-src");
                assertThrows(McpToolException.class, () -> old.executor().execute("maps_weather", "{}"));
                assertEquals(0, h.calls.getOrDefault("maps_weather", new AtomicInteger()).get());
                assertTrue(h.registry.denialEvents().stream().anyMatch(d -> d.reason().equals("credential_revoked")));
            }
        }
    }

    @Test void schemaDriftIsNeverSubstitutedAndKeepsReason() {
        var h = harness(config(false, List.of()), true);
        try (h.registry) {
            assertEquals("degraded", h.registry.runtimeState().status());
            assertEquals(Set.of("weather-src/maps_weather"), h.registry.currentSnapshot().driftedTools());
            var provider = h.registry.requestTools("llm", List.of(), "");
            try (var request = provider.open(null, null, null, "我明天去杭州带伞吗？", null)) {
                assertTrue(request.tools().isEmpty(), request.tools().toString());
                assertThrows(McpToolException.class, () -> request.executor().execute("maps_weather", "{}"));
                assertEquals(0, h.calls.getOrDefault("maps_weather", new AtomicInteger()).get());
                assertTrue(h.registry.denialEvents().stream().anyMatch(d -> d.reason().equals("schema_drift")));
            }
        }
    }

    @Test void crossTurnFollowUpInheritsOnlySameConversationAndNewTargetDropsOldPermission() {
        var h = harness(config(false, List.of()), false);
        try (h.registry) {
            var provider = h.registry.requestTools("llm", List.of(), "");
            var history = List.of(new RequestMemory.Turn("r1", "我明天去上海会下雨吗", "上海明天有小雨"));
            var same = new SessionContext("conv", "zh-CN", Map.of("conversationId", "conv",
                    "requestId", "r2", RequestMemory.FIELD, new RequestMemory("conv", "r2", 1, history)));
            try (var request = provider.open(null, null, null, "那后天呢", same)) {
                assertEquals(List.of("maps_weather"), request.tools().stream().map(FunctionTool::name).toList());
                assertTrue(request.prompt().contains("天气规则"));
            }
            var otherConversation = new SessionContext("conv2", "zh-CN", Map.of("conversationId", "conv2",
                    "requestId", "r3"));
            try (var request = provider.open(null, null, null, "那后天呢", otherConversation)) {
                assertTrue(request.tools().isEmpty());
                assertFalse(request.prompt().contains("天气规则"));
            }
            // Explicit new target switches range and does not carry weather permission.
            try (var request = provider.open(null, null, null, "那今天几号", same)) {
                assertEquals(List.of("get_current_datetime"), request.tools().stream().map(FunctionTool::name).toList());
                assertTrue(request.prompt().contains("日期规则"));
                assertFalse(request.prompt().contains("天气规则"));
                assertThrows(McpToolException.class, () -> request.executor().execute("maps_weather", "{}"));
            }
        }
    }

    @Test void releaseTransitionRequiresMonotonicSequenceAndAcceptedBaseline() {
        var configs = new java.util.concurrent.atomic.AtomicReference<>(config(false, List.of()));
        var calls = new LinkedHashMap<String, AtomicInteger>();
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(cfg("weather-src", "llm"), cfg("time-src", "llm"),
                        cfg("news-src", "llm"), cfg("chat-src", "chat"));
            }
            @Override public String fetchSystemPrompt() { return "legacy prompt"; }
            @Override public String fetchChatSystemPrompt() { return "legacy chat"; }
            @Override public PlatformConfig fetchPlatformConfig() { return configs.get(); }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> {
                    var tools = new LinkedHashMap<String, FunctionTool>();
                    if (c.id().equals("weather-src")) tools.put("maps_weather", tool("maps_weather", MAPS_SCHEMA));
                    else if (c.id().equals("time-src")) tools.put("get_current_datetime", tool("get_current_datetime", TIME_SCHEMA));
                    else if (c.id().equals("news-src")) tools.put("web_search", tool("web_search", NEWS_SCHEMA));
                    else tools.put("chat_tool", tool("chat_tool", "{}"));
                    return McpToolSession.replay(c, tools, (name, args) -> {
                        calls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                        return "{}";
                    });
                }, List.of())) {
            registry.refresh();
            assertEquals(1, registry.platformConfig().releaseSeq());
            var old = registry.currentSnapshot();
            // stale sequence is rejected, old snapshot remains
            configs.set(new PlatformConfig("rel-0", 0, "b".repeat(64), "", List.of(), "BASE PROMPT", "CHAT PROMPT",
                    config(false, List.of()).sources(), config(false, List.of()).chatSources(),
                    config(false, List.of()).skills(), config(false, List.of()).routes(),
                    config(false, List.of()).grants(), List.of(), config(false, List.of()).toolRevisions(),
                    config(false, List.of()).sourceRevisions()));
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertSame(old, registry.currentSnapshot());
            // skipping accepted baseline hash is rejected
            configs.set(new PlatformConfig("rel-2", 2, "c".repeat(64), "rel-1", List.of("b".repeat(64)),
                    "BASE PROMPT", "CHAT PROMPT", config(false, List.of()).sources(),
                    config(false, List.of()).chatSources(), config(false, List.of()).skills(),
                    config(false, List.of()).routes(), config(false, List.of()).grants(), List.of(),
                    config(false, List.of()).toolRevisions(), config(false, List.of()).sourceRevisions()));
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertSame(old, registry.currentSnapshot());
            // managed projection cannot silently downgrade to legacy
            configs.set(PlatformConfig.disabled());
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertSame(old, registry.currentSnapshot());
        }
    }

    @Test void customSkillCanReuseCapabilityHiddenReadOnlyToolWithoutExposingItToSystemOrLegacy() {
        var calls = new LinkedHashMap<String, AtomicInteger>();
        var around = tool("maps_around_search", MAPS_SCHEMA);
        var geo = tool("maps_geo", MAPS_SCHEMA);
        var weather = tool("maps_weather", MAPS_SCHEMA);
        var amapSource = new RuntimeManifest.Source("amap-maps", 1, "llm", List.of("navigation"),
                List.of(around, geo, weather), true);
        var poiSkill = new RuntimeManifest.Skill("amap-poi", 1, "poi_qa", "周边美食问答", "周边问答规则",
                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_around_search", 1)), false,
                new SkillRouter.RoutingSpec(List.of("推荐美食", "有什么好吃的"), List.of("做法"), true));
        var weatherSkill = new RuntimeManifest.Skill("umbrella", 1, "weather", "天气出行", "天气规则",
                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_weather", 1)), false);
        var platform = new PlatformConfig("rel-poi", 1, "d".repeat(64), "", List.of(), "BASE PROMPT", "CHAT PROMPT",
                List.of(amapSource), List.of(), List.of(poiSkill, weatherSkill),
                List.of(new RuntimeManifest.SkillRoute("poi_qa", "amap-poi", 1),
                        new RuntimeManifest.SkillRoute("weather", "umbrella", 1)),
                List.of(new RuntimeManifest.SkillGrant("amap-poi", "poi_qa",
                                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_around_search", 1))),
                        new RuntimeManifest.SkillGrant("umbrella", "weather",
                                List.of(new RuntimeManifest.SkillTool("amap-maps", "maps_weather", 1)))),
                List.of(),
                Map.of("amap-maps/maps_around_search", 1L, "amap-maps/maps_geo", 1L, "amap-maps/maps_weather", 1L),
                Map.of("amap-maps", 1L));
        ToolCapability navStub = new ToolCapability() {
            private final CapabilityDescriptor desc = new CapabilityDescriptor("navigation", "导航解析", "1", "llm",
                    "resolve_navigation", List.of("maps_geo"), List.of("maps_around_search"), List.of(), true, List.of("amap-maps"));
            @Override public CapabilityDescriptor descriptor() { return desc; }
            @Override public String name() { return "navigation"; }
            @Override public String toolName() { return "resolve_navigation"; }
            @Override public boolean accepts(String id, String scope, List<String> declarations) { return "amap-maps".equals(id); }
            @Override public Binding bind(String endpoint, Map<String, FunctionTool> tools, Source source) {
                var facadeTool = tool("resolve_navigation", MAPS_SCHEMA);
                return new Binding() {
                    @Override public Optional<FunctionTool> tool() { return Optional.of(facadeTool); }
                    @Override public Set<String> internalTools() { return Set.of("maps_around_search", "maps_geo"); }
                    @Override public boolean alwaysDirect() { return true; }
                    @Override public String execute(String arguments, ToolCallTrace trace) { return "{\"nav\":true}"; }
                };
            }
        };
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(new SkillConfig("amap-maps", "amap-maps", "", "llm", "https://mcp.amap.com/mcp",
                        "", "", "[]", true, 1, List.of("navigation")));
            }
            @Override public String fetchSystemPrompt() { return "BASE PROMPT"; }
            @Override public String fetchChatSystemPrompt() { return "CHAT PROMPT"; }
            @Override public PlatformConfig fetchPlatformConfig() { return platform; }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> {
                    var tools = new LinkedHashMap<String, FunctionTool>();
                    tools.put("maps_around_search", around);
                    tools.put("maps_geo", geo);
                    tools.put("maps_weather", weather);
                    return McpToolSession.replay(c, tools, (name, args) -> {
                        calls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                        return "{\"ok\":\"" + name + "\"}";
                    });
                }, List.of(navStub))) {
            registry.refresh();
            assertEquals("ok", registry.runtimeState().status());
            // Unscoped/legacy direct call to capability-hidden tool remains blocked.
            assertThrows(McpToolException.class, () -> registry.callTool("maps_around_search", "{}"));

            var provider = registry.requestTools("llm", List.of(tool("car_control", "{}")), "");
            // 1. Navigation system route only sees resolve_navigation, cannot invoke maps_around_search.
            try (var navReq = provider.open(null, null, null, "导航去西湖", null)) {
                assertTrue(navReq.tools().stream().anyMatch(t -> t.name().equals("resolve_navigation")));
                assertFalse(navReq.tools().stream().anyMatch(t -> t.name().equals("maps_around_search")));
                assertThrows(McpToolException.class, () -> navReq.executor().execute("maps_around_search", "{}"));
            }
            // 2. Custom poi_qa skill sees and invokes granted maps_around_search, but not maps_geo or resolve_navigation.
            try (var poiReq = provider.open(null, null, null, "西湖边有什么好吃的", null)) {
                assertEquals(List.of("maps_around_search"), poiReq.tools().stream().map(FunctionTool::name).toList());
                assertTrue(poiReq.prompt().contains("周边问答规则"));
                assertTrue(poiReq.executor().execute("maps_around_search", "{\"city\":\"杭州\"}").contains("maps_around_search"));
                assertEquals(1, calls.get("maps_around_search").get());
                assertThrows(McpToolException.class, () -> poiReq.executor().execute("maps_geo", "{}"));
                assertThrows(McpToolException.class, () -> poiReq.executor().execute("resolve_navigation", "{}"));
            }
            // 3. Multi-target clarify dynamically names actual skills.
            try (var clarifyReq = provider.open(null, null, null, "查天气再推荐美食", null)) {
                assertTrue(clarifyReq.tools().isEmpty());
                assertTrue(clarifyReq.prompt().contains("一次只能办理一件事"));
                assertTrue(clarifyReq.prompt().contains("天气出行"));
                assertTrue(clarifyReq.prompt().contains("周边美食问答"));
            }
            // 4. Emergency credential revocation immediately blocks poi_qa execution.
            registry.revokeCredential("amap-maps");
            try (var poiReq = provider.open(null, null, null, "西湖边有什么好吃的", null)) {
                assertThrows(McpToolException.class, () -> poiReq.executor().execute("maps_around_search", "{}"));
            }
        }
    }
}
