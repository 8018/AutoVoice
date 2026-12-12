package com.autovoice.server.climate;

import com.autovoice.server.contracts.Intent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClimateIntentTest {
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
