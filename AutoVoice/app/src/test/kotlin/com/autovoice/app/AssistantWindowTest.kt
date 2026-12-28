package com.autovoice.app

import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AssistantWindowTest {
    @Test fun `only actual recording shows listening`() {
        val state = UiState(sessionState = VoiceUiPhase.LISTENING, engineReady = true)
        assertEquals(WindowPhase.INIT, windowPhase(state, null))
        assertEquals(WindowPhase.LISTEN, windowPhase(state.copy(recording = true), null))
        assertEquals(WindowPhase.INPUT, windowPhase(state.copy(recording = true, speechDetected = true), null))
        assertEquals(8000L, WindowPhase.LISTEN.timeout)
        assertEquals(WindowPhase.ERROR, windowPhase(state.copy(recording = true), "denied"))
    }

    @Test fun `new command progresses from processing to execution before the reply`() {
        val state = UiState(lastRecognizedText = "打开空调", sessionState = VoiceUiPhase.UNDERSTANDING)
        assertEquals(WindowPhase.THINK, windowPhase(state, null))
        val executing = state.copy(sessionState = VoiceUiPhase.EXECUTING)
        assertEquals(WindowPhase.EXECUTE, windowPhase(executing, null))
        assertEquals(WindowPhase.DONE, windowPhase(executing.copy(
            sessionState = VoiceUiPhase.IDLE, lastReplyText = "空调已打开"), null))
    }

    @Test fun `completion waits for pending work and playback`() {
        val state = UiState(lastReplyText = "导航已开始")
        assertEquals(WindowPhase.THINK, windowPhase(state.copy(cloudPending = true), null))
        assertEquals(WindowPhase.SPEAK, windowPhase(state.copy(sessionState = VoiceUiPhase.SPEAKING), null))
        org.junit.jupiter.api.Assertions.assertNull(WindowPhase.SPEAK.timeout)
        assertEquals(WindowPhase.DONE, windowPhase(state, null))
        assertEquals(10_000L, WindowPhase.DONE.timeout)
    }

    @Test fun `follow up keeps the reply visible until dialogue expires or input starts`() {
        val state = UiState(lastReplyText = "本地新闻", sessionState = VoiceUiPhase.LISTENING,
            followUp = FollowUpPhase.LISTENING)
        assertEquals(WindowPhase.FOLLOW_UP, windowPhase(state, null))
        org.junit.jupiter.api.Assertions.assertNull(WindowPhase.FOLLOW_UP.timeout)
        assertEquals(WindowPhase.INPUT, windowPhase(state.copy(recording = true, speechDetected = true), null))
        assertEquals(WindowPhase.EXPIRED, windowPhase(state.copy(sessionState = VoiceUiPhase.IDLE,
            followUp = FollowUpPhase.ENDED), null))
        assertEquals(0L, WindowPhase.EXPIRED.timeout)
    }
}
