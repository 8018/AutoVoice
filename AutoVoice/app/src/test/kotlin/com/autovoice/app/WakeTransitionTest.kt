package com.autovoice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WakeTransitionTest {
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
