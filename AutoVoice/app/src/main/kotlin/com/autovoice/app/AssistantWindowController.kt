package com.autovoice.app

import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class AssistantWindowController(
    private val scope: CoroutineScope,
    private val canListen: () -> Boolean,
    private val close: () -> Unit,
    private val unavailable: () -> Unit,
) {
    private var input: Job? = null

    fun begin(keyword: Boolean, monitoring: Boolean, state: StateFlow<UiState>, start: () -> Boolean) {
        cancel()
        if (keyword) {
            if (!monitoring) close()
            return
        }
        input = scope.launch {
            val ready = withTimeoutOrNull(15_000) { state.first { it.engineReady } }
            if (ready == null || !canListen() || !start()) unavailable()
        }
    }

    fun cancel() {
        input?.cancel()
        input = null
    }
}

internal enum class WindowPhase(val label: String, val timeout: Long?) {
    CONNECTING("正在连接", null), CHAT_LISTEN("正在听", null),
    INPUT("语音输入", 60_000),
    INIT("正在准备", 16_000), LISTEN("正在听", 8_000), THINK("正在处理", 30_000),
    EXECUTE("执行中", 30_000), CHOOSE("等你选择", 15_000), SPEAK("正在回复", null),
    FOLLOW_UP("可以继续说", null), EXPIRED("已完成", 0L),
    DONE("已完成", 10_000), ERROR("暂不可用", 5_000)
}

internal fun windowPhase(state: UiState, error: String?): WindowPhase = when {
    error != null || state.chatError != null -> WindowPhase.ERROR
    state.chatMode && !state.chatReady -> WindowPhase.CONNECTING
    state.chatMode && state.sessionState != VoiceUiPhase.SPEAKING -> WindowPhase.CHAT_LISTEN
    state.sessionState == VoiceUiPhase.SPEAKING -> WindowPhase.SPEAK
    state.navigationPanel != null -> WindowPhase.CHOOSE
    state.recording && state.speechDetected -> WindowPhase.INPUT
    state.recording -> WindowPhase.LISTEN
    state.sessionState == VoiceUiPhase.EXECUTING -> WindowPhase.EXECUTE
    state.cloudPending || state.sessionState == VoiceUiPhase.UNDERSTANDING -> WindowPhase.THINK
    state.followUp == FollowUpPhase.LISTENING -> WindowPhase.FOLLOW_UP
    state.followUp == FollowUpPhase.ENDED -> WindowPhase.EXPIRED
    state.lastReplyText != null -> WindowPhase.DONE
    else -> WindowPhase.INIT
}
