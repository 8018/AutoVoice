package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class TravelPlanTest {
    private static Optional<TravelPlan> intent(String city, SlotValue days) {
        return TravelPlan.fromIntent(Intent.of("1.0", "travel", "plan_guide", Map.of(
                "city", SlotValue.stringValue(city), "days", days), 1, "test", null));
    }

    @Test void bothEntrancesCountUnicodeCodePoints() {
        String city = "𠮷".repeat(30);
        var expected = Optional.of(new TravelPlan(city, 2));
        String tool = "{\"city\":\"%s\",\"days\":2.0}";
        assertEquals(expected, TravelPlan.fromTool(tool.formatted(city)));
        assertEquals(expected, intent(city, SlotValue.number(2)));
        for (String invalid : new String[]{"", "　 ", city + "市"}) {
            assertTrue(TravelPlan.fromTool(tool.formatted(invalid)).isEmpty());
            assertTrue(intent(invalid, SlotValue.number(2)).isEmpty());
        }
    }

    @Test void rejectsAmbiguousOrMistypedArguments() {
        for (String json : new String[]{"{", "{\"city\":1,\"days\":2}",
                "{\"city\":\"北京\",\"days\":1,\"days\":2}", "{\"city\":\"北京\",\"days\":2} {}"}) {
            assertTrue(TravelPlan.fromTool(json).isEmpty(), json);
        }
        assertTrue(intent("北京", new SlotValue("number", new BigDecimal("2.00000000000000001"), null)).isEmpty());
        assertTrue(intent("北京", SlotValue.number(Double.NaN)).isEmpty());
        assertTrue(intent("北京", SlotValue.number(Double.POSITIVE_INFINITY)).isEmpty());
        assertTrue(intent("北京", SlotValue.number(2).withUnit("hours")).isEmpty());
    }
}
