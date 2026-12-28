package com.autovoice.server.app;

import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.app.BusinessToolAssembly.ReadSettings;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.skillmcp.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class BusinessToolAssemblyWeatherTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-27T16:00:00Z"), ZoneOffset.UTC);
    private static final String WEATHER = "maps_weather";
    private static final ReadPolicy.Source AMAP = new ReadPolicy.Source("amap-maps", 1, WEATHER, 1);
    private static final String FORECAST = """
            {"city":"杭州市","forecasts":[
              {"date":"2026-12-28","week":"1","dayweather":"晴","nightweather":"小雨"}]}
            """;

    @Test void approvalAloneDoesNotImplicitlySelectDayNightFormat() {
        var standalone = new ReadPolicy("enforce", true, true, CLOCK, Set.of(AMAP));
        assertEquals("杭州今天的预报暂时没查到。", answer(AMAP, standalone));
    }

    @Test void liveAndReplayOnlySelectDayNightFormatForThePinnedApproval() {
        for (var source : List.of(AMAP, new ReadPolicy.Source("other", 1, WEATHER, 1),
                new ReadPolicy.Source("amap-maps", 2, WEATHER, 1), new ReadPolicy.Source("amap-maps", 1, WEATHER, 2))) {
            var settings = ReadSettings.from(new MockEnvironment()
                    .withProperty("react.verification", "enforce")
                    .withProperty("react.approved[0].id", source.id())
                    .withProperty("react.approved[0].revision", Long.toString(source.revision()))
                    .withProperty("react.approved[0].tool", WEATHER)
                    .withProperty("react.approved[0].tool-revision", Long.toString(source.toolRevision())));
            var live = settings.policy(CLOCK, false);
            assertEquals(live, settings.policy(CLOCK, true));
            assertEquals(Set.of(source), live.approved());
            assertEquals(source.equals(AMAP) ? "杭州今天白天晴，夜间小雨。" : "杭州今天的预报暂时没查到。",
                    answer(source, live), source.toString());
        }
    }

    private static String answer(ReadPolicy.Source source, ReadPolicy policy) {
        var tool = new FunctionTool(WEATHER, "查询天气", """
                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                """, new ToolExecutionTraits(true, true, false));
        var row = new SkillConfig(source.id(), "天气", "", "llm", "http://unused",
                "", "", "[]", true, source.revision(), List.of());
        var ref = new RuntimeManifest.SkillTool(source.id(), WEATHER, source.toolRevision());
        var config = new PlatformConfig("rel-1", 1, "a".repeat(64), "", List.of("a".repeat(64)), "BASE", "",
                List.of(new RuntimeManifest.Source(source.id(), source.revision(), "llm", List.of(), List.of(tool), true)),
                List.of(), List.of(new RuntimeManifest.Skill("umbrella", 1, "weather", "天气", "天气规则", List.of(ref), false)),
                List.of(new RuntimeManifest.SkillRoute("weather", "umbrella", 1)),
                List.of(new RuntimeManifest.SkillGrant("umbrella", "weather", List.of(ref))),
                List.of(), Map.of(ref.key(), source.toolRevision()), Map.of(source.id(), source.revision()));
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(row); }
            @Override public PlatformConfig fetchPlatformConfig() { return config; }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c, timeout) ->
                        McpToolSession.replay(c, Map.of(WEATHER, tool), (name, args) -> FORECAST), List.of())) {
            registry.refresh();
            try (var request = BusinessToolAssembly.businessTools(registry, policy)
                    .open(null, null, null, "杭州今天天气", null)) {
                var turn = ReadTurn.from(request).orElseThrow();
                var call = new ReadTurn.Call("w", WEATHER, "{\"city\":\"杭州\"}");
                assertTrue(turn.check(List.of(call)).allowed());
                var result = request.executor().execute(WEATHER, call.boundArgs());
                return turn.observe(List.of(new ReadTurn.Outcome(call, result, null))).answer();
            }
        }
    }
}
