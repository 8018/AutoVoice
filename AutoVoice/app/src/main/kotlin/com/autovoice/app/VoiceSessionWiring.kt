package com.autovoice.app

import com.autovoice.tts.api.PlaybackStage
import com.autovoice.voicecore.audio.RenderReferenceFrame
import com.autovoice.voicecore.audio.RenderReferenceSink

/**
 * One session publishes all playback and dialogue handlers together before engine initialization.
 * Events outside that lifetime are dropped, never buffered. Calls already admitted can finish
 * without holding a lock across engine or DM code. Closing is terminal, including on startup failure.
 */
internal class VoiceSessionWiring : AutoCloseable, RenderReferenceSink {
    class Handlers(
        val playbackEvent: (String, String, Map<String, Any?>) -> Unit,
        val isCurrentTurn: (String) -> Boolean,
        val playbackStage: (String, PlaybackStage) -> Unit,
        val playbackEnded: (String) -> Unit,
        val streamCompleted: (String, Boolean) -> Unit,
        val resetDialogue: ((() -> Unit)?) -> Unit,
        val exitDialogue: () -> Unit,
        val dismissGuide: (String) -> Unit,
        val narrate: (String, String?) -> Unit,
    )

    private sealed interface State {
        data object Assembling : State
        class Active(val handlers: Handlers, val render: RenderReferenceSink? = null) : State
        data object Closed : State
    }

    @Volatile private var state: State = State.Assembling
    private val active get() = state as? State.Active

    @Synchronized fun activate(handlers: Handlers) {
        check(state === State.Assembling) { "Session already activated or closed" }
        state = State.Active(handlers)
    }

    // Capture may reopen during engine reconfiguration. A late sink cannot reopen the session.
    @Synchronized fun bindRenderSink(sink: RenderReferenceSink?) {
        active?.let { state = State.Active(it.handlers, sink) }
    }

    @Synchronized override fun close() {
        state = State.Closed
    }

    override fun acceptRender(frame: RenderReferenceFrame) = active?.render?.acceptRender(frame) ?: false

    override fun invalidateRender(playbackId: Long) {
        active?.render?.invalidateRender(playbackId)
    }

    val isActive get() = active != null

    fun dismissGuide(turn: String) {
        dispatch { dismissGuide.invoke(turn) }
    }

    fun isCurrentTurn(turnId: String) = active?.handlers?.isCurrentTurn(turnId) == true

    fun dispatch(event: Handlers.() -> Unit) {
        active?.handlers?.event()
    }

    fun reset(afterReset: () -> Unit) {
        dispatch { resetDialogue { if (isActive) afterReset() } }
    }
}
