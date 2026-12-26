package com.autovoice.server.contracts.cost;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CostLedgerTest {
    @Test void summaryRetainsNoCallerCollections() {
        var alerts = new java.util.ArrayList<String>();
        var summary = new com.autovoice.server.contracts.cost.CostLedger.Summary(
                "today", 1, 0, 0, null, null, 0, false, null, null, null, alerts);
        alerts.add("late");
        assertTrue(summary.alerts().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> summary.services().clear());
    }
}
