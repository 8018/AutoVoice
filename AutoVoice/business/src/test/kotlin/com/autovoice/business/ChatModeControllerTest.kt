package com.autovoice.business

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ChatModeControllerTest {
    @Test fun channelAlreadyReleasedStillClearsSelection() {
        val manager = ChatModeController { enabled -> enabled }
        assertTrue(manager.setChatMode(true))
        assertTrue(manager.setChatMode(false))
        assertFalse(manager.isChatMode)
        assertFalse(manager.setChatMode(false))
        assertTrue(manager.setChatMode(true))
    }

    @Test
    fun `chat domain changes once and rejected capture change does not publish mode`() {
        val applied = mutableListOf<Boolean>()
        var allow = false
        val manager = ChatModeController { enabled ->
            applied += enabled
            allow
        }
        assertFalse(manager.setChatMode(true))
        assertFalse(manager.isChatMode)
        allow = true
        assertTrue(manager.setChatMode(true))
        assertTrue(manager.isChatMode)
        assertFalse(manager.setChatMode(true))
        assertTrue(manager.setChatMode(false))
        assertFalse(manager.isChatMode)
        assertEquals(listOf(true, true, false), applied)
    }
}
