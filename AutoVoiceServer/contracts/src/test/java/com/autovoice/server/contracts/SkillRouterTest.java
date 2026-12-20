package com.autovoice.server.contracts;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SkillRouterTest {
    @Test void rangesAreNormalizedAndUnknownValuesRejected() {
        assertEquals(List.of("weather", "datetime", "news"), SkillRouter.BUSINESS_RANGES);
        assertEquals(List.of("weather", "datetime", "news", "chat"), SkillRouter.SUPPORTED_RANGES);
        assertEquals("weather", SkillRouter.normalizeRange(" WEATHER "));
        assertTrue(SkillRouter.isSupportedRange(" chat "));
        assertFalse(SkillRouter.isSupportedRange("unknown"));
        assertEquals("", SkillRouter.normalizeRange(null));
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
