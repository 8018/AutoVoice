package com.autovoice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WakeTransitionTest {
    @Test fun `thirty polling only cycles tolerate duplicate events and late keyguard release`() {
        var paused = false
        var capturing = true
        var starts = 0
        repeat(30) {
            for (unlocked in listOf(false, false, false, true, true)) {
                when (wakeTransition(paused, true, unlocked, unlocked, capturing)) {
                    WakeTransition.PAUSE -> { paused = true; capturing = false }
                    WakeTransition.RESUME -> { paused = false; capturing = true; starts++ }
                    WakeTransition.STOP -> error("unexpected stop")
                    WakeTransition.NONE -> Unit
                }
                assertEquals(unlocked, capturing)
            }
        }
        assertEquals(30, starts)
    }

    @Test fun `missing broadcasts and stale capture request recover without repeated starts`() {
        assertEquals(WakeTransition.NONE, wakeTransition(true, true, false, false, false))
        assertEquals(WakeTransition.RESUME, wakeTransition(true, true, true, true, false))
        assertEquals(WakeTransition.RESUME, wakeTransition(false, true, true, true, false))
        assertEquals(WakeTransition.NONE, wakeTransition(false, true, true, true, true))
        assertEquals(WakeTransition.STOP, wakeTransition(false, false, true, true, false))
    }

    @Test fun `retry stalled capture twice then stop until user restarts`() {
        val health = WakeHealth()
        assertEquals(Recovery.WAIT, health.check(0, false))
        assertEquals(Recovery.WAIT, health.check(1999, false))
        assertEquals(Recovery.RETRY, health.check(2000, false))
        assertEquals(Recovery.WAIT, health.check(3000, false))
        assertEquals(Recovery.RETRY, health.check(4000, false))
        assertEquals(Recovery.STOP, health.check(6000, false))
        assertEquals(Recovery.WAIT, health.check(7000, true))
        assertEquals(Recovery.WAIT, health.check(9000, false))
        assertEquals(Recovery.RETRY, health.check(11000, false))
    }
    @Test fun `lock suspends once and screen on alone does not resume`() {
        assertEquals(WakeTransition.PAUSE, wakeTransition(false, true, false, true))
        assertEquals(WakeTransition.NONE, wakeTransition(true, true, false, false))
        assertEquals(WakeTransition.NONE, wakeTransition(true, true, true, false))
        assertEquals(WakeTransition.RESUME, wakeTransition(true, true, true, true))
        assertEquals(WakeTransition.NONE, wakeTransition(false, true, true, true))
    }

    @Test fun `permission or role loss takes precedence even during lock and unlock`() {
        for (paused in listOf(true, false)) {
            for (unlocked in listOf(true, false)) {
                assertEquals(WakeTransition.STOP, wakeTransition(paused, false, unlocked, true))
            }
        }
    }

    @Test fun `temporary disconnect retries until first accepted request`() = kotlinx.coroutines.runBlocking {
        var attempts = 0
        assertEquals(true, requestWakeWindow({ true }, { ++attempts == 3 }, {}))
        assertEquals(3, attempts)
    }

    @Test fun `permission loss or stop cancels remaining attempts`() = kotlinx.coroutines.runBlocking {
        var enabled = true
        var attempts = 0
        assertEquals(false, requestWakeWindow({ enabled }, { attempts++; false }, { enabled = false }))
        assertEquals(1, attempts)
    }

    @Test fun `permanent disconnect is bounded and next keyword can retry`() = kotlinx.coroutines.runBlocking {
        var attempts = 0
        assertEquals(false, requestWakeWindow({ true }, { attempts++; false }, {}))
        assertEquals(5, attempts)
        assertEquals(true, requestWakeWindow({ true }, { true }, {}))
    }
}
