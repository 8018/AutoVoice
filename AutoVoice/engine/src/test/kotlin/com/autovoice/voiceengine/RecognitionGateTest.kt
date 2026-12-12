package com.autovoice.voiceengine

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RecognitionGateTest {
    @Test
    fun `repeated start keeps its permit and wake replaces all zones with one new permit`() {
        val gate = RecognitionGate()
        assertTrue(gate.startRecognition(1))
        val original = gate.admitInput(1)
        assertFalse(gate.startRecognition(1))
        assertSame(original, gate.admitInput(1))
        gate.startRecognition(2)
        val passenger = gate.admitInput(2)
        assertEquals(setOf(original, passenger), gate.restartRecognitionForWake(2).toSet())
        assertFalse(gate.accepts(original))
        assertFalse(gate.accepts(passenger))
        assertNull(gate.admitInput(1))
        assertTrue(gate.accepts(gate.admitInput(2)))
    }

    @Test
    fun `initially disabled and invalidates old input across disable and reenable`() {
        val gate = RecognitionGate()
        assertNull(gate.admitInput())
        gate.startRecognition()
        val first = gate.admitInput()
        assertTrue(gate.accepts(first))
        gate.stopRecognition()
        assertFalse(gate.accepts(first))
        assertNull(gate.admitInput())
        gate.startRecognition()
        assertFalse(gate.accepts(first))
        assertTrue(gate.accepts(gate.admitInput()))
    }

    @Test
    fun `stopping one zone preserves others and zero invalidates all outstanding permits`() {
        val gate = RecognitionGate()
        gate.startRecognition(2)
        val passenger = gate.admitInput(2)
        assertNull(gate.admitInput(1))
        gate.startRecognition(1)
        val driver = gate.admitInput(1)
        gate.stopRecognition(1)
        assertTrue(gate.accepts(passenger))
        assertFalse(gate.accepts(driver))
        gate.startRecognition(1)
        val reopened = gate.admitInput(1)
        assertFalse(gate.accepts(driver))
        assertTrue(gate.accepts(reopened))
        gate.stopRecognition(0)
        assertFalse(gate.accepts(reopened))
        assertFalse(gate.accepts(passenger))
    }

    @Test
    fun `permit cannot be reused by a replacement engine`() {
        val first = RecognitionGate().apply { startRecognition() }
        val second = RecognitionGate().apply { startRecognition() }
        assertFalse(second.accepts(first.admitInput()))
    }
}
