package com.autovoice.app

import com.autovoice.app.presentation.UiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantWindowControllerTest {
    private val state = MutableStateFlow(UiState())
    private var permitted = true
    private var starts = 0
    private var closes = 0
    private var errors = 0

    private fun TestScope.controller() = AssistantWindowController(
        backgroundScope, { permitted }, { closes++ }, { errors++ },
    )

    @Test fun `manual input rechecks permission after startup and can be retried`() = runTest {
        val controller = controller()
        controller.begin(false, false, state) { starts++; true }
        runCurrent()
        permitted = false
        state.value = UiState(engineReady = true)
        runCurrent()
        assertEquals(0, starts)
        assertEquals(1, errors)
        permitted = true
        controller.begin(false, false, state) { starts++; true }
        runCurrent()
        assertEquals(1, starts)
    }

    @Test fun `keyword replaces pending manual input without starting a second capture`() = runTest {
        val controller = controller()
        controller.begin(false, false, state) { starts++; true }
        runCurrent()
        controller.begin(true, true, state) { starts++; true }
        advanceTimeBy(16000)
        assertEquals(0, starts)
        assertEquals(0, errors)
        assertEquals(0, closes)
        controller.begin(true, false, state) { starts++; true }
        assertEquals(1, closes)
    }

    @Test fun `hiding cancels the readiness timeout`() = runTest {
        val controller = controller()
        controller.begin(false, false, state) { true }
        advanceTimeBy(14999)
        assertEquals(0, errors)
        controller.cancel()
        advanceTimeBy(20000)
        assertEquals(0, errors)
        controller.begin(false, false, state) { true }
        advanceTimeBy(15000)
        runCurrent()
        assertEquals(1, errors)
    }
}
