package com.autovoice.business

import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperationIdTest {
    private fun resolve(domain: String, action: String, slots: Map<String, SlotValue> = emptyMap()) =
        BusinessCommand("turn", Intent("1.0", domain, action, slots, 1.0, "test")).operationId?.id

    @Test fun `operation ids are unique and independent of turn and domain aliases`() {
        assertEquals(OperationId.entries.size, OperationId.entries.map { it.id }.toSet().size)
        assertEquals("climate.power_on", resolve("climate", "power_on"))
        assertEquals("window.power_on", resolve("window", "power_on"))
        assertNull(resolve("window", "set_temperature"))
        assertNull(resolve("unknown", "power_on"))
    }

    @Test fun `navigation operations resolve from current and legacy commands`() {
        assertEquals("navigation.navigate", resolve("navigation", "navigate"))
        assertEquals("navigation.plan_route", resolve("navigation", "navigate",
            mapOf("waypoints" to SlotValue.StringValue("[{}]"))))
        assertEquals("navigation.select", resolve("navigation", "navigate",
            mapOf("navigationOperation" to SlotValue.StringValue("select"))))
        assertEquals("navigation.select", resolve("navigation", "navigate",
            mapOf("candidateId" to SlotValue.StringValue("c1"))))
        assertEquals("navigation.choose_destination", resolve("navigation", "choose_destination"))
        assertEquals("navigation.cancel_navigation", resolve("navigation", "cancel_navigation"))
        assertNull(resolve("navigation", "select"))
    }
}
