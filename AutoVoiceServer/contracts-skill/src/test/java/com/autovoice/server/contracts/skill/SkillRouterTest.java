package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SkillRouterTest {
    @Test void rangesAreNormalizedAndReservedOrInvalidValuesRejected() {
        assertEquals(List.of("weather", "datetime", "news"), SkillRouter.BUSINESS_RANGES);
        assertEquals(List.of("weather", "datetime", "news", "chat"), SkillRouter.SUPPORTED_RANGES);
        assertEquals("weather", SkillRouter.normalizeRange(" WEATHER "));
        assertTrue(SkillRouter.isSupportedRange(" chat "));
        assertTrue(SkillRouter.isBuiltinBusinessRange("weather"));
        assertFalse(SkillRouter.isBuiltinBusinessRange("poi_qa"));
        assertEquals("poi_qa", SkillRouter.normalizeRange(" POI_QA "));
        assertTrue(SkillRouter.isBusinessRange("ride-hailing"));
        assertTrue(SkillRouter.isBusinessRange("car_control"));
        assertFalse(SkillRouter.isBusinessRange("chat"));
        assertFalse(SkillRouter.isSupportedRange("none"));
        assertFalse(SkillRouter.isSupportedRange("system"));
        assertFalse(SkillRouter.isSupportedRange("a"));
        assertFalse(SkillRouter.isSupportedRange("bad space"));
        assertFalse(SkillRouter.isSupportedRange("../escape"));
        assertEquals("", SkillRouter.normalizeRange(null));
    }

    @Test void routingSpecNormalizesTermsAndManifestKeepsV3HashCompatibility() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var spec = new SkillRouter.RoutingSpec(List.of(" 周边美食 ", "周边美食", "", "咖啡推荐"), List.of(" 导航 "), true);
        assertEquals(List.of("周边美食", "咖啡推荐"), spec.keywords());
        assertEquals(List.of("导航"), spec.excludeKeywords());
        assertFalse(spec.isEmpty());

        var legacySkill = new RuntimeManifest.Skill("umbrella", 1, "weather", "天气", "规则", List.of(), false);
        var defaultRoutingSkill = new RuntimeManifest.Skill("umbrella", 1, "weather", "天气", "规则",
                List.of(), false, SkillRouter.RoutingSpec.EMPTY);
        var customSkill = new RuntimeManifest.Skill("poi", 1, "poi_qa", "周边问答", "规则",
                List.of(), false, spec);
        var mcpSource = new RuntimeManifest.Source("amap-maps", 1, "llm", List.of(), List.of(), true);
        var explicitMcp = new RuntimeManifest.Source("amap-maps", 1, "llm", List.of(), List.of(), true, List.of(), "mcp");

        var m1 = RuntimeManifest.create("gw", "sha", 1, 0, "ok", "p", "", List.of(mcpSource), List.of(),
                List.of(legacySkill), List.of(), List.of(), List.of(), List.of(), "candidate", java.util.Map.of(), "m", 1, "r1");
        var m2 = RuntimeManifest.create("gw", "sha", 1, 0, "ok", "p", "", List.of(explicitMcp), List.of(),
                List.of(defaultRoutingSkill), List.of(), List.of(), List.of(), List.of(), "candidate", java.util.Map.of(), "m", 1, "r1");
        var m3 = RuntimeManifest.create("gw", "sha", 1, 0, "ok", "p", "", List.of(mcpSource), List.of(),
                List.of(customSkill), List.of(), List.of(), List.of(), List.of(), "candidate", java.util.Map.of(), "m", 1, "r1");

        assertEquals(m1.contentHash(), m2.contentHash());
        assertFalse(mapper.writeValueAsString(legacySkill).contains("\"routing\""));
        assertFalse(mapper.writeValueAsString(mcpSource).contains("\"kind\""));
        assertNotEquals(m1.contentHash(), m3.contentHash());
        assertTrue(m3.intact());
        var roundTrip = mapper.readValue(mapper.writeValueAsString(m3), RuntimeManifest.class);
        assertEquals(m3, roundTrip);
        assertTrue(roundTrip.intact());
    }

    @Test void contextAndDecisionSnapshotTheirLists() {
        var ranges = new java.util.ArrayList<>(List.of("news", "weather"));
        var context = new SkillRouter.Context("c", "", "", false, "", false, false, null, null, ranges);
        var decision = SkillRouter.Decision.clarify(ranges, "multiple_business_targets");
        ranges.clear();
        assertEquals(List.of("news", "weather"), context.availableRanges());
        assertEquals(context.availableRanges(), decision.candidates());
        assertThrows(UnsupportedOperationException.class, () -> decision.candidates().clear());
        assertThrows(UnsupportedOperationException.class, () -> context.availableRanges().clear());
    }

    @Test void contractsDoNotOwnRoutingPolicy() {
        assertThrows(NoSuchMethodException.class,
                () -> SkillRouter.class.getDeclaredMethod("route", String.class, SkillRouter.Context.class));
    }
}
