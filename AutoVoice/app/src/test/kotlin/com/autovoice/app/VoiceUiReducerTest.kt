package com.autovoice.app

import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import com.autovoice.dm.dialog.DialogueSnapshot
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.api.CaptureState
import com.autovoice.voiceengine.api.TextSubmission
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VoiceUiReducerTest {
    @Test fun `only a follow up window expires on return to idle`() {
        val ordinary = VoiceUiReducer.dialogue(UiState(), DialogueSnapshot(DialogueState.LISTENING))
        assertEquals(FollowUpPhase.NONE, VoiceUiReducer.dialogue(ordinary, DialogueSnapshot()).followUp)
        val followUp = VoiceUiReducer.dialogue(ordinary,
            DialogueSnapshot(DialogueState.LISTENING, followUpOriginRecordId = "turn"))
        assertEquals(FollowUpPhase.LISTENING, followUp.followUp)
        assertEquals(FollowUpPhase.ENDED, VoiceUiReducer.dialogue(followUp, DialogueSnapshot()).followUp)
        assertEquals(VoiceUiPhase.EXECUTING, VoiceUiReducer.dialogueToUiPhase(DialogueState.RESPONDING))
        assertEquals(VoiceUiPhase.SPEAKING, VoiceUiReducer.dialogueToUiPhase(DialogueState.SPEAKING))
    }

    @Test fun `capture errors take precedence and recovery clears stale component warnings`() {
        val error = ComponentError(ErrorCode.SDK_AUTH_FAILED)
        val runtime = ComponentStatus(ComponentDescriptor("iflytek.runtime", "aikit", "shared"), 0,
            lifecycle = Lifecycle.FAILED, error = error)
        val wake = ComponentStatus(ComponentDescriptor("wake", "iflytek.ivw", "open"), 1,
            lifecycle = Lifecycle.BLOCKED, rootCauseId = runtime.componentId)
        val health = ComponentHealthSnapshot(components = listOf(runtime, wake).associateBy { it.componentId })
        val failed = VoiceUiReducer.projectHealthAndCapture(UiState(), health,
            CaptureState(wakeError = "capture", frontendUnavailable = true), false)
        assertEquals("capture", failed.wakeError)
        assertTrue(failed.speechFrontendUnavailable)
        val blocked = VoiceUiReducer.projectHealthAndCapture(failed, health, CaptureState(), false)
        assertEquals(error.message, blocked.wakeError)
        assertFalse(blocked.speechFrontendUnavailable)
        val ready = VoiceUiReducer.projectHealthAndCapture(blocked, ComponentHealthSnapshot(),
            CaptureState(wakeListening = true), false)
        assertNull(ready.wakeError)
        assertTrue(ready.wakeListening)
    }

    @Test fun `duplicate and unavailable routes give distinct guidance until accepted`() {
        val offline = VoiceUiReducer.textSubmitted(UiState(), TextSubmission.NO_ROUTE)
        assertTrue(offline.textInputError!!.contains("模式"))
        val duplicate = VoiceUiReducer.textSubmitted(offline, TextSubmission.DUPLICATE_REQUEST)
        assertTrue(duplicate.textInputError!!.contains("重复"))
        assertNull(VoiceUiReducer.textSubmitted(duplicate, TextSubmission.ACCEPTED).textInputError)
    }
}
