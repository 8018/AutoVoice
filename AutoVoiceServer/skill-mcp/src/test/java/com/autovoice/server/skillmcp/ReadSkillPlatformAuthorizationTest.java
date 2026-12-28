package com.autovoice.server.skillmcp;

import static com.autovoice.server.skillmcp.SkillPlatformAuthorizationTest.MAPS_SCHEMA;
import static com.autovoice.server.skillmcp.SkillPlatformAuthorizationTest.cfg;
import static com.autovoice.server.skillmcp.SkillPlatformAuthorizationTest.tool;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.skill.RuntimeManifest.*;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider.Request;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReadSkillPlatformAuthorizationTest {
    private static final String W = "maps_weather";
    private static final String D = "get_current_datetime";
    private static final String CITY = "{\"city\":\"杭州\"}";
    private static final String TODAY = "{\"offsetDays\":0,\"timezone\":\"Asia/Shanghai\"}";
    private static final String TOMORROW = "{\"offsetDays\":1,\"timezone\":\"Asia/Shanghai\"}";
    private static final String DATE_RESULT = """
            {"date":"2026-12-16","weekday":"周三","timezone":"Asia/Shanghai","offsetDays":1}
            """;
    private static final String BOTH = "今天几号杭州明天会下雨吗";
    private static final String IF = "明天星期几，如果是周三，再查杭州那天会不会下雨";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private static final ReadPolicy ALL = ReadPolicy.replay("enforce", true, true, CLOCK);
    private static final FunctionTool DATE = tool(D, """
            {"type":"object","properties":{"timezone":{"type":"string"},"offsetDays":{"type":"integer"}}}
            """);
    private final AtomicInteger calls = new AtomicInteger();
    private int version = 1;
    private boolean grantWeather = true;
    private boolean duplicate;
    private boolean drift;
    private boolean shared;
    private ToolInjector injector = new DirectToolInjector();

    private PlatformConfig manifest() {
        var w = new SkillTool("weather-src", W, 1);
        var d = new SkillTool("datetime-src", D, 1);
        var sources = new ArrayList<>(List.of(
                new Source(w.sourceId(), 1, "llm", List.of(), List.of(tool(W, MAPS_SCHEMA)), true),
                new Source(d.sourceId(), 1, "llm", List.of(), List.of(DATE), true)));
        if (duplicate) sources.add(new Source("other-src", 1, "llm", List.of(), List.of(tool(W, MAPS_SCHEMA)), true));
        var calendar = shared ? List.of(d, w) : List.of(d);
        return new PlatformConfig("rel-" + version, version, (version == 1 ? "a" : "b").repeat(64),
                version == 1 ? "" : "rel-1", List.of("a".repeat(64)), "BASE", "", sources, List.of(),
                List.of(new Skill("umbrella", version, "weather", "天气", "天气规则", List.of(w), false),
                        new Skill("calendar", 1, "datetime", "日期", "日期规则", calendar, false)),
                List.of(new SkillRoute("weather", "umbrella", version), new SkillRoute("datetime", "calendar", 1)),
                List.of(new SkillGrant("umbrella", "weather", grantWeather ? List.of(w) : List.of()),
                        new SkillGrant("calendar", "datetime", calendar)),
                List.of(), Map.of(w.key(), 1L, d.key(), 1L), Map.of(w.sourceId(), 1L, d.sourceId(), 1L));
    }

    private McpSkillRegistry registry() {
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return manifest().sources().stream().map(s -> cfg(s.id(), "llm")).toList();
            }
            @Override public PlatformConfig fetchPlatformConfig() { return manifest(); }
        };
        var registry = new McpSkillRegistry(client, injector, new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) -> {
                    var definition = c.id().equals("datetime-src") ? DATE : tool(W, drift ? "{}" : MAPS_SCHEMA);
                    return McpToolSession.replay(c, Map.of(definition.name(), definition), (name, args) -> {
                        calls.incrementAndGet();
                        return D.equals(name) ? DATE_RESULT : "{}";
                    });
                }, List.of());
        registry.refresh();
        return registry;
    }

    private Request open(McpSkillRegistry registry, ReadPolicy policy, String input) {
        return registry.requestTools("llm", List.of(), "", null, policy).open(null, null, null, input, null);
    }

    private static ReadTurn acceptWeather(Request request) {
        var turn = ReadTurn.from(request).orElseThrow();
        assertTrue(turn.check(List.of(new ReadTurn.Call("w", W, CITY))).allowed());
        return turn;
    }

    @Test void oneLeaseAndNoSelectorOrForeignSkillDispatch() {
        try (var r = registry()) {
            var snapshot = r.currentSnapshot();
            try (var request = open(r, ALL, BOTH)) {
                var turn = ReadTurn.from(request).orElseThrow();
                assertEquals(1, snapshot.activeLeases());
                var forged = "{\"city\":\"杭州\",\"skillId\":\"calendar\"}";
                var wrapped = "{\"name\":\"maps_weather\",\"arguments\":{\"city\":\"杭州\"}}";
                int id = 0;
                for (var attempt : List.of(new ReadTurn.Call("get", "mcp_tools_get", "{}"),
                        new ReadTurn.Call("execute", "mcp_tools_execute", wrapped),
                        new ReadTurn.Call("foreign", W, forged), new ReadTurn.Call("third", "web_search", "{}"))) {
                    assertFalse(turn.check(List.of(new ReadTurn.Call("d" + id++, D, TODAY), attempt)).allowed());
                    assertThrows(ToolFailure.class, () -> request.executor().execute(D, TODAY));
                    assertThrows(ToolFailure.class, () -> request.executor().execute(attempt.name(), attempt.boundArgs()));
                }
                acceptWeather(request);
                assertThrows(ToolFailure.class, () -> request.executor().execute(W, forged));
                assertThrows(ToolFailure.class, () -> request.executor().execute(W, "{\"city\":\"苏州\"}"));
                assertThrows(ToolFailure.class, () -> request.executor().execute(D, TODAY));
                assertEquals(0, calls.get());
                request.executor().execute(W, CITY);
                assertEquals(1, calls.get());
                assertEquals(1, snapshot.activeLeases());
            }
            assertEquals(0, snapshot.activeLeases());
        }
    }

    @Test void revokeAfterOpen() {
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            var turn = acceptWeather(request);
            assertEquals(2, turn.visibleTools().size());
            r.revokeCredential("weather-src");
            assertEquals(List.of(D), turn.visibleTools().stream().map(FunctionTool::name).toList());
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertFalse(turn.check(List.of(new ReadTurn.Call("w2", W, CITY), new ReadTurn.Call("d", D, TODAY))).allowed());
            assertThrows(ToolFailure.class, () -> request.executor().execute(D, TODAY));
            assertEquals(0, calls.get());
        }
    }

    @Test void revokeAfterVerifiedDate() {
        try (var r = registry(); var request = open(r, ALL, IF)) {
            var turn = ReadTurn.from(request).orElseThrow();
            var date = new ReadTurn.Call("d", D, TOMORROW);
            assertTrue(turn.check(List.of(date)).allowed());
            String reply = request.executor().execute(D, TOMORROW);
            turn.observe(List.of(new ReadTurn.Outcome(date, reply, null)));
            assertEquals(List.of(W), turn.visibleTools().stream().map(FunctionTool::name).toList());
            acceptWeather(request);
            r.revokeCredential("weather-src");
            assertTrue(turn.visibleTools().isEmpty());
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertEquals(1, calls.get());
        }
    }

    @Test void versionDriftRevokesOnlyItsOwner() {
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            var turn = acceptWeather(request);
            var pinned = r.currentSnapshot();
            version++;
            r.refresh();
            assertEquals(2, r.platformConfig().releaseSeq());
            assertEquals(1, pinned.activeLeases());
            assertEquals(0, r.currentSnapshot().activeLeases());
            assertEquals(List.of(D), turn.visibleTools().stream().map(FunctionTool::name).toList());
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertEquals(0, calls.get());
        }
    }

    @Test void versionChangeAtAdmissionStopsReplay() {
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            acceptWeather(request);
            StageGate gate = () -> {
                if (version == 1) {
                    version++;
                    r.refresh();
                }
                return true;
            };
            var trace = new ToolCallTrace.Scoped(ToolCallTrace.NONE, gate);
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY, trace));
            assertEquals(2, r.platformConfig().releaseSeq());
            assertEquals(0, calls.get());
        }
    }

    @Test void duplicateOwnerDenied() {
        duplicate = true;
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            assertFalse(r.currentSnapshot().managed());
            assertTrue(ReadTurn.from(request).isEmpty());
            assertTrue(request.tools().isEmpty());
            assertEquals(0, calls.get());
        }
    }

    @Test void oneNameGrantedByBothSkillsIsAmbiguous() {
        shared = true;
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            assertTrue(r.currentSnapshot().managed());
            assertTrue(ReadTurn.from(request).isEmpty());
            assertTrue(request.tools().isEmpty());
        }
    }

    @Test void missingGrantCannotCreatePair() {
        grantWeather = false;
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            assertTrue(r.currentSnapshot().managed());
            assertTrue(ReadTurn.from(request).isEmpty());
            assertTrue(request.tools().isEmpty());
        }
    }

    @Test void dynamicSelectorCannotCreatePair() {
        injector = new SelectorToolInjector();
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            assertTrue(r.currentSnapshot().managed());
            assertTrue(ReadTurn.from(request).isEmpty());
            assertTrue(request.tools().isEmpty());
        }
    }

    @Test void unknownSourceOrRevisionHasNoParser() {
        try (var r = registry()) {
            for (var bad : List.of(new ReadPolicy.Source("other-src", 1, W, 1),
                    new ReadPolicy.Source("weather-src", 2, W, 1), new ReadPolicy.Source("weather-src", 1, W, 2))) {
                var policy = new ReadPolicy("enforce", true, true, CLOCK,
                        Set.of(bad, new ReadPolicy.Source("datetime-src", 1, D, 1)));
                try (var request = open(r, policy, BOTH)) {
                    assertTrue(ReadTurn.from(request).isEmpty());
                    assertTrue(request.tools().isEmpty());
                }
            }
        }
    }

    @Test void schemaDriftDoesNotBorrowAnotherGrant() {
        drift = true;
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            assertTrue(r.currentSnapshot().driftedTools().contains("weather-src/" + W));
            assertTrue(ReadTurn.from(request).isEmpty());
            assertTrue(request.tools().isEmpty());
        }
    }

    @Test void observePreservesSingleSkillProjectionAndDispatch() {
        try (var r = registry();
             var original = open(r, ReadPolicy.OFF, "杭州明天会下雨吗");
             var observe = open(r, ReadPolicy.replay("observe", true, true, CLOCK), "杭州明天会下雨吗")) {
            assertTrue(ReadTurn.from(observe).orElseThrow().observeOnly());
            assertEquals(original.tools(), observe.tools());
            assertEquals(original.prompt(), observe.prompt());
            assertEquals(original.temperature(), observe.temperature());
            assertEquals(0, calls.get());
            assertEquals(original.executor().execute(W, CITY), observe.executor().execute(W, CITY));
            assertEquals(2, calls.get());
        }
    }

    @Test void switchesCannotExpandProtectedInputs() {
        try (var r = registry()) {
            for (String mode : List.of("off", "observe")) {
                try (var request = open(r, ReadPolicy.replay(mode, true, true, CLOCK), BOTH)) {
                    assertTrue(ReadTurn.from(request).isEmpty());
                    assertTrue(request.tools().isEmpty());
                }
            }
            var p1 = ReadPolicy.replay("enforce", false, true, CLOCK);
            var p2 = ReadPolicy.replay("enforce", true, false, CLOCK);
            try (var w = open(r, p1, "杭州明天会下雨吗"); var pair = open(r, p1, BOTH);
                 var conditional = open(r, p2, IF); var active = open(r, ALL, IF)) {
                assertTrue(ReadTurn.from(w).isPresent());
                assertTrue(ReadTurn.from(pair).isEmpty());
                assertTrue(ReadTurn.from(conditional).isEmpty());
                assertEquals(List.of(D), ReadTurn.from(active).orElseThrow().visibleTools().stream().map(FunctionTool::name).toList());
                assertThrows(ToolFailure.class, () -> active.executor().execute(W, CITY));
            }
            for (String key : List.of("businessContext", "reactInputRewritten", "chatEvent")) {
                var context = new SessionContext("conv", "zh-CN", Map.of(key, true));
                try (var request = r.requestTools("llm", List.of(), "", null, ALL)
                        .open(null, null, null, BOTH, context)) {
                    assertTrue(ReadTurn.from(request).isEmpty(), key);
                }
            }
            for (String input : List.of("翻译‘查天气再播新闻’", "今天的新闻里提到天气预警了吗",
                    "导航到上海天气博物馆", "查天气再播新闻", "关窗再导航回家", "退出对话", "杭州")) {
                try (var request = open(r, ALL, input)) {
                    assertTrue(ReadTurn.from(request).isEmpty(), input);
                    assertTrue(request.tools().stream().noneMatch(t -> W.equals(t.name())), input);
                }
            }
            assertEquals(0, calls.get());
        }
    }

    @Test void weatherRestrictionsCloseBothTheModelViewAndDirectExecutor() {
        try (var r = registry()) {
            for (String input : List.of("别查杭州明天的天气", "杭州明天会下雨吗？先不要查",
                    "如果明天是周四，再查杭州天气", "明天是工作日才查杭州天气", "明天星期几，如果是工作日，再查杭州天气",
                    "杭州和苏州明天哪个更热？")) {
                try (var request = open(r, ALL, input)) {
                    var turn = ReadTurn.from(request).orElseThrow();
                    assertTrue(turn.visibleTools().isEmpty(), input);
                    assertFalse(turn.check(List.of(new ReadTurn.Call("w", W, CITY))).allowed(), input);
                    assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY), input);
                    assertEquals(ReadTurn.Next.FINISH, turn.reviewAnswer().next(), input);
                }
            }
            assertEquals(0, calls.get());
        }
    }

    @Test void excludedWeatherCannotBeDispatchedEvenIfDateApprovalIsMissing() {
        var weatherOnly = new ReadPolicy("enforce", true, true, CLOCK, Set.of(new ReadPolicy.Source("weather-src",1,W,1)));
        try (var r = registry()) {
            for (var policy : List.of(ALL,weatherOnly)) {
                try (var req = open(r,policy,"今天几号，不用查天气")) {
                    var turn = ReadTurn.from(req).orElseThrow();
                    assertEquals(policy == ALL ? List.of(D) : List.of(), req.tools().stream().map(FunctionTool::name).toList());
                    assertFalse(turn.check(List.of(new ReadTurn.Call("w",W,CITY))).allowed());
                    assertThrows(ToolFailure.class, () -> req.executor().execute(W,CITY));
                    if (policy == weatherOnly) {
                        assertTrue(turn.answer().contains("未能核实"));
                        assertThrows(ToolFailure.class, () -> req.executor().execute(D,TODAY));
                    }
                }
            }
            assertEquals(0,calls.get());
        }
    }

    @Test void missingDateApprovalNeverRestoresUnconditionalWeather() {
        var weatherOnly = new ReadPolicy("enforce", true, true, CLOCK, Set.of(new ReadPolicy.Source("weather-src",1,W,1)));
        try (var r = registry(); var request = open(r, weatherOnly, IF)) {
            var turn = ReadTurn.from(request).orElseThrow();
            assertTrue(request.tools().isEmpty());
            assertTrue(turn.visibleTools().isEmpty());
            assertTrue(turn.answer().contains("？"));
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertEquals(0, calls.get());
        }
    }

    @Test void aPositiveWeatherClauseDoesNotBorrowExcludedOrMissingGrants() {
        String input = "不要查苏州，只查杭州明天的天气";
        try (var r = registry(); var request = open(r, ALL, input)) {
            var turn = ReadTurn.from(request).orElseThrow();
            assertEquals(List.of(W), turn.visibleTools().stream().map(FunctionTool::name).toList());
            var other = "{\"city\":\"苏州\"}";
            assertFalse(turn.check(List.of(new ReadTurn.Call("other", W, other))).allowed());
            assertFalse(turn.check(List.of(new ReadTurn.Call("date", D, TOMORROW))).allowed());
            acceptWeather(request);
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, other));
            assertThrows(ToolFailure.class, () -> request.executor().execute(D, TOMORROW));
            assertEquals(0,calls.get());
        }
        grantWeather = false;
        try (var r = registry(); var request = open(r, ALL, input)) {
            assertTrue(request.tools().isEmpty());
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertEquals(0,calls.get());
        }
    }

    @Test void offAndObserveKeepLegacyScopeAndTheWeekdaySwitchControlsConditions() {
        try (var r = registry()) {
            for (String input : List.of("不用查杭州明天的天气", "如果明天是周四，再查杭州天气", "杭州和苏州明天哪个更热？")) {
                try (var off = open(r, ReadPolicy.OFF, input);
                     var observe = open(r, ReadPolicy.replay("observe",true,true,CLOCK), input)) {
                    assertEquals(off.tools(), observe.tools(),input);
                    assertEquals(off.prompt(), observe.prompt(),input);
                    assertTrue(ReadTurn.from(off).isEmpty());
                    assertEquals(input.contains("哪个") ? List.of() : List.of(W),
                            off.tools().stream().map(FunctionTool::name).toList());
                }
            }
            for (String question : List.of("查不查天气", "要不要查杭州天气", "需不需要查天气", "杭州明天会不会下雨")) {
                try (var req = open(r, ALL, question)) {
                    assertEquals(List.of(W), req.tools().stream().map(FunctionTool::name).toList(), question);
                }
            }
            try (var p2 = open(r, ReadPolicy.replay("enforce",true,false,CLOCK), "如果明天是周四，再查杭州天气")) {
                assertTrue(ReadTurn.from(p2).isEmpty());
                assertEquals(List.of(W),p2.tools().stream().map(FunctionTool::name).toList());
            }
        }
    }

    @Test void ordinaryGatewayContextWithNullTaskStillEnablesReads() {
        var ctx = new SessionContext("c","zh-CN", Map.of()).withAttr("businessContext", null);
        try (var r = registry()) {
            for (var text : List.of("杭州明天会下雨吗", BOTH, IF)) {
                try (var request = r.requestTools("llm", List.of(), "", null, ALL)
                        .open(null, null, null, text, ctx)) {
                    assertTrue(ReadTurn.from(request).isPresent(),text);
                }
            }
        }
    }

    @Test void eachApprovedTargetCanOnlyBeDispatchedOnce() {
        try (var r = registry(); var request = open(r, ALL, BOTH)) {
            acceptWeather(request);
            request.executor().execute(W, CITY);
            assertThrows(ToolFailure.class, () -> request.executor().execute(W, CITY));
            assertEquals(1, calls.get());
        }
    }

    @Test void rollbackForNewRequestsCannotReissueAnInFlightRead() {
        try (var r = registry(); var active = open(r, ALL, BOTH)) {
            var pinned = acceptWeather(active);
            try (var next = open(r, ReadPolicy.OFF, BOTH)) {
                assertTrue(ReadTurn.from(next).isEmpty());
                assertTrue(next.tools().isEmpty());
                assertEquals(0, calls.get());
            }
            assertSame(pinned, ReadTurn.from(active).orElseThrow());
            active.executor().execute(W, CITY);
            assertThrows(ToolFailure.class, () -> active.executor().execute(W, CITY));
            assertEquals(1, calls.get());
        }
    }
}
