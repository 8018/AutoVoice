package com.autovoice.business
import com.autovoice.business.api.*

import com.autovoice.voicecore.Intent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DomainAdapterRegistryTest {
    @Test
    fun `new business action is added as a plugin without a core switch`() {
        var calls = 0
        val seat = object : DomainAdapter {
            override val domain = "seat"
            override fun claim(intent: Intent) = intent.domain == domain && intent.intent == "heat_on"
            override fun normalize(intent: Intent) = intent
            override fun execute(command: BusinessCommand): BusinessResult {
                calls++
                return BusinessResult.applied("座椅加热已打开")
            }
        }
        val registry = DomainAdapterRegistry(listOf(seat))
        val command = BusinessCommand("record-1", Intent(
            "1.0", "seat", "heat_on", emptyMap(), 1.0, "test",
        ))
        val result = registry.handle(command)
        assertEquals(BusinessResult.Status.APPLIED, result.status)
        assertEquals("座椅加热已打开", result.speakText)
        assertEquals(1, calls)
        assertEquals(BusinessResult.Status.REJECTED,
            registry.handle(command.copy(intent = command.intent.copy(domain = "unknown"))).status)
    }

    @Test
    fun `duplicate domains fail at composition time`() {
        val first = object : DomainAdapter {
            override val domain = "same"
            override fun execute(command: BusinessCommand) = BusinessResult.applied()
        }
        assertThrows(IllegalArgumentException::class.java) {
            DomainAdapterRegistry(listOf(first, first))
        }
    }
}
