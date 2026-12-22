package com.autovoice.app

import com.autovoice.voiceengine.api.CaptureState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Only speech and playback transitions restart idle time. Silent PCM and health updates do not. */
internal suspend fun monitorChat(
    capture: StateFlow<CaptureState>,
    playback: StateFlow<Boolean>,
    started: Long,
    now: () -> Long = System::nanoTime,
    phase: (Boolean) -> Unit,
    end: (String?) -> Unit,
) {
    val remaining = 10_000 - (now() - started) / 1_000_000
    val connected = withTimeoutOrNull(remaining) {
        capture.first { !it.chatMode || !it.recording || it.chatReady }
    }
    if (connected == null) return end("闲聊连接超时，请重新进入")
    capture.combine(playback) { state, speaking ->
        Triple(state.chatMode && state.recording && state.chatReady, state.chatActivity, speaking)
    }.distinctUntilChanged().collectLatest { (live, _, speaking) ->
        if (!live) return@collectLatest end("闲聊连接中断，请重新进入")
        phase(speaking)
        if (!speaking) {
            delay(30_000)
            end(null)
        }
    }
}
