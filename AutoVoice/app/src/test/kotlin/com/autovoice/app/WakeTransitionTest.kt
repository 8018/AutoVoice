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
}
