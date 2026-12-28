package com.autovoice.server.contracts.invite;

import java.util.ArrayList;
import com.autovoice.server.contracts.cost.CostLedger.Amount;
import com.autovoice.server.contracts.invite.ProviderPricing.Usage;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ProviderPricingTest {
    @Test void onlyConsistentCountersReleaseTheReservation() {
        var charges = new ArrayList<Amount>();
        for (var usage : new Usage[]{null, new Usage(0,1,0,null,null), new Usage(10,-1,0,null,null),
                new Usage(10,3,11,null,null), new Usage(10,3,-1,null,null),
                new Usage(10,3,4,5,13), new Usage(10,3,4,6,12),
                new Usage(Integer.MAX_VALUE,1,0,null,Integer.MIN_VALUE)}) {
            ProviderPricing.settleDeepSeek(receipt -> charges.add((Amount) receipt), usage);
        }
        assertTrue(charges.isEmpty());
        ProviderPricing.settleDeepSeek(receipt -> charges.add((Amount) receipt), new Usage(10,3,4,6,13));
        ProviderPricing.settleDeepSeek(receipt -> charges.add((Amount) receipt), new Usage(10,3,null,null,null));
        assertEquals(36160L, charges.getFirst().nanos());
        assertEquals(44000L, charges.getLast().nanos());
    }

    @Test void codePointsAndRoundingAreStable() {
        assertEquals(100_000L, ProviderPricing.speech("😀").nanos());
        assertEquals(0, ProviderPricing.speech(null).chars());
        assertEquals(300_000L, ProviderPricing.speech("A😀温").nanos());
        assertEquals(2_058_000L, ProviderPricing.deepSeek(1, 1).ceilingNanos());
        assertThrows(IllegalArgumentException.class, () -> ProviderPricing.deepSeek(262145, 1));
    }
}
