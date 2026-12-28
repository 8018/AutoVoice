package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import com.autovoice.app.health.CapabilityEvaluator
import com.autovoice.dm.dialog.DialogueSnapshot
import com.autovoice.dm.dialog.DialogueState
import com.autovoice.voicecore.health.ComponentHealthSnapshot
import com.autovoice.voicecore.health.Lifecycle
import com.autovoice.voiceengine.api.CaptureState
import com.autovoice.voiceengine.api.TextSubmission

internal object VoiceUiReducer {
    /** 单一投影入口：统一合并健康快照与采集快照，消除两路异步流互相覆写 vad/frontend/wakeError 的踩踏。 */
    fun projectHealthAndCapture(
        current: UiState,
        health: ComponentHealthSnapshot,
        captureState: CaptureState,
        cloudRouteEnabled: Boolean,
    ): UiState {
        val wake = health.components["wake"]
        return current.copy(
            componentHealth = health,
            capabilities = capabilities(current.mode, health, captureState, cloudRouteEnabled),
            recording = captureState.recording && current.chatMode == captureState.chatMode,
            wakeListening = captureState.wakeListening,
            chatError = current.chatError.takeUnless { captureState.recording && !captureState.chatMode },
            openMicBargeInAvailable = captureState.openMicBargeInAvailable,
            permissionHint = captureState.permissionRequired,
            vadUnavailable = captureState.vadUnavailable || health.components["vad"]?.lifecycle == Lifecycle.FAILED,
            speechFrontendUnavailable = captureState.frontendUnavailable || health.components["frontend"]?.lifecycle == Lifecycle.FAILED,
            wakeError = captureState.wakeError
                ?: wake?.error?.message
                ?: wake?.rootCauseId?.let { id -> health.components[id]?.error?.message },
        )
    }

    fun capabilities(
        mode: DemoMode,
        health: ComponentHealthSnapshot,
        captureState: CaptureState,
        cloudRouteEnabled: Boolean,
    ) = CapabilityEvaluator.evaluate(health, mode == DemoMode.DEMO_FULL,
        captureState.auxiliaryBridgeAvailable, captureState.localBridgeAvailable, cloudRouteEnabled,
        captureState.frontendUnavailable, captureState.openMicDeviceValidated)

    fun dialogue(current: UiState, snapshot: DialogueSnapshot): UiState {
        val state = dialogueToUiPhase(snapshot.state)
        val followUp = when {
            snapshot.state == DialogueState.LISTENING && snapshot.followUpOriginRecordId != null ->
                FollowUpPhase.LISTENING
            state == VoiceUiPhase.IDLE && current.followUp != FollowUpPhase.NONE -> FollowUpPhase.ENDED
            else -> FollowUpPhase.NONE
        }
        return current.copy(sessionState = state, followUp = followUp)
    }

    fun dialogueToUiPhase(state: DialogueState): VoiceUiPhase = when (state) {
        DialogueState.DORMANT -> VoiceUiPhase.IDLE
        DialogueState.LISTENING -> VoiceUiPhase.LISTENING
        DialogueState.PROCESSING -> VoiceUiPhase.UNDERSTANDING
        DialogueState.RESPONDING -> VoiceUiPhase.EXECUTING
        DialogueState.SPEAKING -> VoiceUiPhase.SPEAKING
    }

    fun textSubmitted(current: UiState, outcome: TextSubmission): UiState =
        current.copy(textInputError = when (outcome) {
            TextSubmission.ACCEPTED -> null
            TextSubmission.NO_ROUTE -> "当前模式不支持云端文字输入"
            TextSubmission.BUSY -> "文字输入暂不可用，请稍后重试"
            TextSubmission.DUPLICATE_REQUEST -> "请勿重复发送"
        })
}
