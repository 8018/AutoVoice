package com.autovoice.server.climate;

import com.autovoice.server.contracts.Intent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClimateIntentTest {
    @Test void sharedBoundariesPreserveOrderAndRejectCorruptResults() throws Exception {
        var mapper = new ObjectMapper();
        var cases = mapper.readTree(getClass().getResource("/climate-boundaries.json"));
        assertFalse(cases.isEmpty());
        for (var row : cases) {
            var response = row.get("response");
            var result = ClimateIntent.decode(response.toString());
            assertEquals(!response.isEmpty(), result.isPresent(), row.path("name").asText());
            if (result.isPresent()) {
                var slots = result.get().slots();
                assertTrue(ClimateIntent.validSlots(slots));
                assertEquals(response.get("actions"), mapper.readTree((String) slots.get("actions").value()));
            }
            if (row.has("invalidResponse")) {
                var invalid = row.get("invalidResponse");
                assertTrue(ClimateIntent.decode(invalid.toString()).isEmpty());
                assertFalse(ClimateIntent.validSlots(java.util.Map.of("actions",
                        com.autovoice.server.contracts.SlotValue.stringValue(invalid.get("actions").toString()))));
            }
            if (row.has("malformedResponse"))
                assertThrows(java.io.IOException.class,
                        () -> ClimateIntent.decode(row.get("malformedResponse").asText()));
        }
    }

    @Test void legacyGatewayNormalizesToSharedDeviceCandidate() throws Exception {
        var mapper = new ObjectMapper();
        var old = mapper.readTree(getClass().getResource("/gateway-reply-action.json")).at("/payload/intent");
        var target = ClimateIntent.normalizeTarget(mapper.treeToValue(old, Intent.class)).orElseThrow();
        var expected = mapper.readTree(getClass().getResource("/nlu-driver.json"));
        var candidate = com.autovoice.server.contracts.SemanticCandidate.nlu("turn-24",
                new com.autovoice.server.contracts.SemanticCandidate.Action("action", target));
        assertEquals(expected, mapper.valueToTree(candidate));
        assertTrue(ClimateIntent.validSlots(target.slots()));
        var broken = old.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) broken.at("/slots/temperature")).put("unit", "fahrenheit");
        assertTrue(ClimateIntent.normalizeTarget(mapper.treeToValue(broken, Intent.class)).isEmpty());
    }
    @Test void matchesAndroidFixtureAndRejectsPartialCommands() throws Exception {
        var mapper = new ObjectMapper();
        var intent = mapper.readValue(getClass().getResource("/climate-apply.json"), Intent.class);
        var response = mapper.createObjectNode().put("confidence", intent.confidence());
        var actions = response.putArray("actions");
        actions.addObject().put("op", "power").put("value", "on");
        actions.addObject().put("op", "temperature").put("value", 23);
        actions.addObject().put("op", "fan").put("value", 3);
        assertEquals(mapper.valueToTree(intent), mapper.valueToTree(ClimateIntent.decode(response.toString()).orElseThrow()));
        assertTrue(ClimateIntent.decode(response.put("confidence", .1).toString()).isEmpty());
        response.put("confidence", .9);
        actions.addObject().put("op", "fan").put("value", 8);
        assertTrue(ClimateIntent.decode(response.toString()).isEmpty());
    }
}
