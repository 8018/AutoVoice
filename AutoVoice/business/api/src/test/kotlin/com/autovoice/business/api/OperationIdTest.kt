package com.autovoice.business.api

import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperationIdTest {
    private fun resolve(domain: String, action: String, slots: Map<String, SlotValue> = emptyMap()) =
        BusinessCommand("turn", Intent("1.0", domain, action, slots, 1.0, "test")).operationId?.id

    @Test fun `business subset retains enum order and canonical lookup`() {
        val ids = listOf(
            "climate.apply", "climate.power_on", "climate.power_off", "climate.set_temperature",
            "window.power_on", "window.power_off", "conversation.enter_chat", "conversation.exit_chat",
            "conversation.exit_dialogue", "news.read_briefing", "travel.plan_guide",
        )
        assertEquals(ids, OperationId.entries.map { it.id })
        ids.forEach { id -> assertEquals(id, resolve(id.substringBefore('.'), id.substringAfter('.'))) }
        assertNull(resolve("navigation", "stop_navigation"))
    }

    @Test fun `operation ids are unique and independent of turn and domain aliases`() {
        assertEquals(OperationId.entries.size, OperationId.entries.map { it.id }.toSet().size)
        assertEquals("climate.power_on", resolve("climate", "power_on"))
        assertEquals("window.power_on", resolve("window", "power_on"))
        assertNull(resolve("window", "set_temperature"))
        assertNull(resolve("unknown", "power_on"))
    }

    @Test fun `navigation requires the adopted input owner even with old action metadata`() {
        assertNull(resolve("navigation", "navigate"))
        assertNull(resolve("navigation", "navigate",
            mapOf("waypoints" to SlotValue.StringValue("[{}]"))))
        assertNull(resolve("navigation", "navigate",
            mapOf("navigationOperation" to SlotValue.StringValue("select"))))
        assertNull(resolve("navigation", "navigate",
            mapOf("candidateId" to SlotValue.StringValue("c1"))))
        assertNull(resolve("navigation", "choose_destination"))
        assertNull(resolve("navigation", "cancel_navigation"))
        assertNull(resolve("navigation", "select"))
    }
}
