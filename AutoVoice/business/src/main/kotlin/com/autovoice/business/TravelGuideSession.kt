package com.autovoice.business

import com.autovoice.common.api.ContentOperation

data class TravelGuideSnapshot(
    val turnId: String = "",
    val visible: Boolean = false,
    val generating: Boolean = false,
    val markdown: String = "",
    val error: String? = null,
)

/** Serializes gateway effects and snapshot delivery with admission, replacement and terminal frames. */
class TravelGuideSession(
    private val startStream: (segmentId: String, turnId: String) -> Unit,
    private val cancelStream: (segmentId: String) -> Unit,
    private val publish: (TravelGuideSnapshot) -> Unit,
) {
    private var state = TravelGuideSnapshot()
    private var confirmedTurn: String? = null
    private var segmentId: String? = null
    private var started = false
    private var closed = false
    /** Only server-reviewed delta speech. Null revokes queued and active playback for this turn. */
    @Volatile var onNarration: (String, String?) -> Unit = { _, _ -> }

    private fun update(next: TravelGuideSnapshot) {
        state = next
        publish(next)
    }

    @Synchronized fun confirmTurn(turn: String) {
        if (closed) return
        confirmedTurn = turn
        if (state.turnId != turn && (state.visible || state.generating)) interrupt()
    }

    fun admit(turn: String, segment: String?) = admitResolved(turn) { segment }

    @Synchronized internal fun admitResolved(turn: String, resolve: (String) -> String?) {
        if (closed || turn.isBlank() || confirmedTurn?.let { it != turn } == true || state.turnId == turn) return
        if (state.generating) interrupt()
        val segment = resolve(turn)
        if (segment.isNullOrBlank()) {
            update(TravelGuideSnapshot(turn, visible = true, error = "旅行指南连接不可用"))
            return
        }
        segmentId = segment
        started = false
        update(TravelGuideSnapshot(turn, visible = true, generating = true))
        try {
            startStream(segment, turn)
        } catch (_: Exception) {
            transportLost()
        }
    }

    @Synchronized fun frame(turn: String, segment: String, operation: ContentOperation, text: String, speech: String? = null) {
        if (segmentId != segment || state.turnId != turn) return
        when (operation) {
            ContentOperation.START -> started = true
            ContentOperation.DELTA -> if (started && text.isNotEmpty() && text.length <= 24_000 - state.markdown.length) {
                update(state.copy(markdown = state.markdown + text))
                if (state.visible && !speech.isNullOrBlank() && speech.length <= 512)
                    onNarration(turn, speech)
            }
            ContentOperation.COMPLETE -> if (started) finish()
            ContentOperation.ERROR -> finish(text)
            ContentOperation.INVALID -> Unit
        }
    }

    @Synchronized fun dismiss(turn: String) {
        if (state.turnId == turn && state.visible) {
            onNarration(turn, null)
            update(state.copy(visible = false))
        }
    }

    @Synchronized fun transportLost() {
        if (state.generating) finish("旅行指南连接已中断")
    }

    private fun finish(error: String? = null) {
        segmentId = null
        started = false
        if (error != null) onNarration(state.turnId, null)
        update(state.copy(generating = false, error = error))
    }

    private fun interrupt() {
        val retired = segmentId
        segmentId = null
        started = false
        onNarration(state.turnId, null)
        update(state.copy(visible = false, generating = false))
        if (retired != null) runCatching { cancelStream(retired) }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        if (state.generating) interrupt()
        else dismiss(state.turnId)
    }
}
