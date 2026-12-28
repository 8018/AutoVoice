package com.autovoice.app

import com.autovoice.app.presentation.UiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeMonitoringControllerTest {
    @Test fun lockDuringChatEndsOnceEvenIfWindowDetachesSynchronously() = runTest {
        val controller = controller()
        controller.started()
        ui.value = UiState(chatMode = true, recording = true)
        lateinit var close: () -> Unit
        close = { controller.detachWindow(close) }
        controller.attachWindow(close)
        device.locked = true
        controller.checkMonitoring()
        controller.detachWindow(close)
        assertFalse(capturing)
        assertEquals(1, ended)
    }

    private class Device : ListeningEnvironment {
        var locked = false
        var permitted = true
        var attempts = 0
        override fun unlocked() = !locked
        override fun allowed() = permitted
        override fun canListen() = !locked && permitted
        override fun isAssistant() = true
        override fun invokeWindow(): Boolean {
            attempts++
            return true
        }
    }

    private val device = Device()
    private val ui = MutableStateFlow(UiState())
    private var capturing = false
    private var ended = 0
    private var stops = 0

    private fun TestScope.controller() = WakeMonitoringController(
        backgroundScope, device,
        WakeInput(ui, { capturing = true }, { capturing = false }, { ended++ }, {}, {}),
        updateNotice = { _, _ -> }, stopForeground = { stops++ },
    ).also { it.observe() }

    @Test fun `submitted window times out once without cancelling wake monitoring`() = runTest {
        val controller = controller()
        controller.started()
        controller.onKeyword()
        runCurrent()
        controller.onKeyword()
        advanceTimeBy(4999)
        assertEquals(0, ended)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, ended)
        assertEquals(1, device.attempts)
        assertTrue(controller.monitoring.value)
        assertTrue(capturing)
        assertEquals(0, stops)
    }

    @Test fun `locking cancels startup and unlocking grants a fresh startup window`() = runTest {
        val controller = controller()
        controller.started()
        advanceTimeBy(29000)
        device.locked = true
        controller.checkMonitoring()
        advanceTimeBy(40000)
        assertFalse(capturing)
        assertEquals(0, stops)
        device.locked = false
        controller.checkMonitoring()
        assertTrue(capturing)
        advanceTimeBy(29999)
        assertEquals(0, stops)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, stops)
        assertFalse(capturing)
    }

    @Test fun `window attachment cancels timeout and page dismissal leaves monitoring active`() = runTest {
        val controller = controller()
        controller.setPage(true)
        controller.started()
        controller.setPage(false)
        controller.onKeyword()
        runCurrent()
        var closed = false
        controller.attachWindow { closed = true }
        advanceTimeBy(6000)
        assertEquals(0, ended)
        assertTrue(capturing)
        device.permitted = false
        controller.checkMonitoring()
        assertTrue(closed)
        assertFalse(capturing)
        assertFalse(controller.monitoring.value)
    }
}
