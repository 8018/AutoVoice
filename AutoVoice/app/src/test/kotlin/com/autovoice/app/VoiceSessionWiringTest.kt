package com.autovoice.app

import com.autovoice.tts.api.PlaybackStage
import com.autovoice.voicecore.audio.RenderReferenceFrame
import com.autovoice.voicecore.audio.RenderReferenceSink
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VoiceSessionWiringTest {
    private val session = VoiceSessionWiring()
    private val calls = mutableListOf<String>()
    private var resetFinished: (() -> Unit)? = null
    private val handlers = VoiceSessionWiring.Handlers(
        playbackEvent = { stage, _, _ -> calls.add(stage) },
        isCurrentTurn = { it == "current" },
        playbackStage = { _, stage -> calls.add(stage.wire) },
        playbackEnded = { calls.add("ended") },
        streamCompleted = { _, _ -> calls.add("stream") },
        resetDialogue = { resetFinished = it },
        exitDialogue = { calls.add("exit") },
        narrate = { _, _ -> calls.add("speech") },
        dismissGuide = { calls.add("dismiss") },
    )
    private val frame = RenderReferenceFrame(1L, 0L, 0L, byteArrayOf(1, 2))
    private val render = object : RenderReferenceSink {
        override fun acceptRender(frame: RenderReferenceFrame) = calls.add("render")
        override fun invalidateRender(playbackId: Long) { calls.add("invalidate") }
    }

    private fun emit() {
        session.dispatch {
            playbackEvent("event", "info", emptyMap())
            playbackStage("current", PlaybackStage.STARTED)
            playbackEnded("current")
            streamCompleted("current", false)
            narrate("current", "text")
            exitDialogue()
        }
        session.dismissGuide("current")
        session.reset { calls.add("reset") }
        session.invalidateRender(1)
    }

    @Test fun eventsRequireActivationAndAreNeverReplayed() {
        session.bindRenderSink(render)
        emit()
        assertFalse(session.acceptRender(frame))
        assertFalse(session.isCurrentTurn("current"))
        assertNull(resetFinished)
        session.activate(handlers)
        assertTrue(calls.isEmpty())
        assertFalse(session.acceptRender(frame))
        assertTrue(session.isCurrentTurn("current"))
        assertFalse(session.isCurrentTurn("old"))
        session.bindRenderSink(render)
        assertTrue(session.acceptRender(frame))
        emit()
        requireNotNull(resetFinished).invoke()
        assertEquals(listOf("render", "event", "start", "ended", "stream", "speech", "exit", "dismiss",
            "invalidate", "reset"), calls)
        session.bindRenderSink(null)
        assertFalse(session.acceptRender(frame))
        assertThrows(IllegalStateException::class.java) { session.activate(handlers) }
    }

    @Test fun closingRejectsLateEngineBindingAndOutstandingResetCompletion() {
        session.activate(handlers)
        session.bindRenderSink(render)
        session.reset { calls.add("late") }
        val completion = requireNotNull(resetFinished)
        session.close()
        session.close()
        completion()
        session.bindRenderSink(render)
        emit()
        assertTrue(calls.isEmpty())
        assertFalse(session.isCurrentTurn("current"))
        assertFalse(session.acceptRender(frame))
        assertThrows(IllegalStateException::class.java) { session.activate(handlers) }
    }

    @Test fun startupFailureCanCloseBeforeActivation() {
        session.close()
        assertThrows(IllegalStateException::class.java) { session.activate(handlers) }
        emit()
        assertTrue(calls.isEmpty())
    }
}
