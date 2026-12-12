package com.autovoice.voiceengine.request

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReplyCaptionArbiterTest {
    @Test fun `only adopted turns publish latest snapshots and finish exactly once`() {
        val seen = mutableListOf<Pair<String, String>>()
        val gate = ReplyCaptionArbiter { id, text -> seen += id to text }
        gate.begin("local")
        gate.accept("local", "discard me", true)
        gate.discard("local")
        gate.release("local")
        gate.begin("cloud")
        gate.accept("cloud", "a", false)
        gate.accept("cloud", "ab", false)
        gate.release("cloud")
        gate.release("cloud")
        repeat(80) { gate.begin("noise-$it") }
        gate.accept("cloud", "abc", true)
        gate.accept("cloud", "late", true)
        gate.begin("next")
        gate.release("next")
        gate.accept("next", "ok", true)
        assertEquals(listOf("cloud" to "ab", "cloud" to "abc", "next" to "ok"), seen)
    }
}
