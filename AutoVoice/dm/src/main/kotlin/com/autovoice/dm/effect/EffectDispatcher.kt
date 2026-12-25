package com.autovoice.dm.effect

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.BusinessHandler
import com.autovoice.business.api.DmEffect
import com.autovoice.business.api.DmReceipt
import com.autovoice.business.api.ListeningPolicy
import com.autovoice.business.api.PlaybackStop
import com.autovoice.business.api.TaskEnd
import com.autovoice.tts.api.PlaybackInterruptionReason
import com.autovoice.tts.api.RealtimePlaybackToken
import com.autovoice.tts.api.TtsOutput
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voiceengine.api.EngineDialoguePort
import com.autovoice.voiceengine.api.MicrophoneRoute
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single FIFO executor for immutable DM effects. Enqueue happens under a small queue lock; TTS,
 * engine and business calls run after that lock is released, so callbacks from adapters can
 * safely re-enter the DM.
 */
class EffectDispatcher(
    private val tts: TtsOutput,
    private val engine: EngineDialoguePort,
    private val business: BusinessHandler? = null,
) {
    private class PendingEffect(
        val effect: DmEffect,
        val onSettled: ((List<DmReceipt>, Throwable?) -> Unit)? = null,
        val eligible: (() -> Boolean)? = null,
    ) {
        val receipts = mutableListOf<DmReceipt>()
        @Volatile var failure: Throwable? = null
    }

    private val lock = Any()
    private val queue = ArrayDeque<PendingEffect>()
    private var draining = false
    private val taskPresentedListeners = CopyOnWriteArrayList<(DmEffect.PresentTask) -> Unit>()
    private val taskEndedListeners = CopyOnWriteArrayList<(TaskEnd) -> Unit>()
    private val contextListeners = CopyOnWriteArrayList<(DmEffect) -> Unit>()
    private val streamListeners = CopyOnWriteArrayList<(DmEffect.StreamAudio, AudioStreamEnd) -> Unit>()
    private val realtimeListeners =
        CopyOnWriteArrayList<(DmEffect.StreamRealtimeAudio, AudioStreamEnd) -> Unit>()

    fun observeTaskPresented(listener: (DmEffect.PresentTask) -> Unit): AutoCloseable {
        taskPresentedListeners.add(listener)
        return AutoCloseable { taskPresentedListeners.remove(listener) }
    }

    fun observeTaskEnded(listener: (TaskEnd) -> Unit): AutoCloseable {
        taskEndedListeners.add(listener)
        return AutoCloseable { taskEndedListeners.remove(listener) }
    }

    fun observeContext(listener: (DmEffect) -> Unit): AutoCloseable {
        contextListeners.add(listener)
        return AutoCloseable { contextListeners.remove(listener) }
    }

    fun observeStreamCompleted(
        listener: (DmEffect.StreamAudio, AudioStreamEnd) -> Unit,
    ): AutoCloseable {
        streamListeners.add(listener)
        return AutoCloseable { streamListeners.remove(listener) }
    }

    fun observeRealtimeCompleted(
        listener: (DmEffect.StreamRealtimeAudio, AudioStreamEnd) -> Unit,
    ): AutoCloseable {
        realtimeListeners.add(listener)
        return AutoCloseable { realtimeListeners.remove(listener) }
    }

    fun dispatch(effect: DmEffect) = dispatch(listOf(effect))

    fun dispatch(effects: List<DmEffect>) {
        if (effects.isEmpty()) return
        dispatchPending(effects.map { PendingEffect(it) })
    }

    /** Enqueue one effect and deliver its identity-bound receipt without blocking any thread. */
    fun dispatch(effect: DmEffect, onSettled: (List<DmReceipt>, Throwable?) -> Unit) {
        dispatchPending(listOf(PendingEffect(effect, onSettled)))
    }

    /** Recheck after FIFO delay, immediately before committing the external call. */
    internal fun dispatchIf(
        effect: DmEffect,
        eligible: () -> Boolean,
        onSettled: ((List<DmReceipt>, Throwable?) -> Unit)? = null,
    ) {
        dispatchPending(listOf(PendingEffect(effect, onSettled, eligible)))
    }

    private fun dispatchPending(pending: List<PendingEffect>) {
        var drainNow = false
        synchronized(lock) {
            pending.forEach { queue.addLast(it) }
            if (!draining) {
                draining = true
                drainNow = true
            }
        }
        if (drainNow) drainLoop()
    }

    private fun drainLoop() {
        var failure: Throwable? = null
        while (true) {
            val pending = synchronized(lock) {
                if (queue.isEmpty()) {
                    draining = false
                    null
                } else {
                    queue.removeFirst()
                }
            } ?: break
            var execError: Throwable? = null
            try {
                if (pending.eligible?.invoke() != false) execute(pending.effect, pending.receipts)
            } catch (error: Throwable) {
                execError = error
                pending.failure = error
                if (failure == null) failure = error
            }
            try {
                pending.onSettled?.invoke(pending.receipts.toList(), execError)
            } catch (callbackError: Throwable) {
                if (failure == null) failure = callbackError
            }
        }
        failure?.let { throw it }
    }

    private fun execute(effect: DmEffect, receipts: MutableList<DmReceipt>) {
        when (effect) {
            is DmEffect.Speak -> {
                val audio = effect.audioReply
                if (audio != null) tts.play(effect.recordId, audio)
                else tts.speak(effect.recordId, requireNotNull(effect.text))
            }
            is DmEffect.SetListeningPolicy -> engine.setRoute(when (effect.route) {
                ListeningPolicy.IDLE -> MicrophoneRoute.Idle
                ListeningPolicy.TURN -> MicrophoneRoute.Turn
                ListeningPolicy.FOLLOW_UP -> MicrophoneRoute.FollowUp(effect.sessionId, effect.recordId)
            })
            is DmEffect.StopPlayback -> tts.stop(when (effect.reason) {
                PlaybackStop.NEW_TURN -> PlaybackInterruptionReason.NEW_TURN
                PlaybackStop.STOP_ONLY -> PlaybackInterruptionReason.STOP_ONLY
                PlaybackStop.INTERACTION_CLOSED -> PlaybackInterruptionReason.INTERACTION_CLOSED
            })
            is DmEffect.StreamAudio -> tts.playStream(effect.recordId, effect.reply) { end ->
                streamListeners.forEach { it(effect, end) }
            }
            is DmEffect.StreamRealtimeAudio -> {
                // Only the playback owns this callback. Interrupted streams may never call it.
                val delivered = java.util.concurrent.atomic.AtomicBoolean()
                tts.playRealtimeStream(
                    RealtimePlaybackToken(effect.playbackGeneration, effect.responseId),
                    effect.reply,
                ) { end ->
                    if (!effect.reply.completion.isCancelled && delivered.compareAndSet(false, true)) {
                        realtimeListeners.forEach { it(effect, end) }
                    }
                }
            }
            is DmEffect.PresentTask -> taskPresentedListeners.forEach { it(effect) }
            is DmEffect.EndTask -> taskEndedListeners.forEach { it(effect.end) }
            is DmEffect.PublishContext, is DmEffect.CloseContext ->
                contextListeners.forEach { it(effect) }
            is DmEffect.ExecuteBusiness -> {
                val handler = business
                    ?: throw UnsupportedOperationException("No business handler registered for $effect")
                try {
                    val result = handler.handle(BusinessCommand(effect.recordId, effect.intent))
                    receipts += DmReceipt.BusinessCompleted(
                        effect.sessionId, effect.recordId, effect.taskKey?.ver, result,
                    )
                } catch (error: Exception) {
                    receipts += DmReceipt.BusinessFailed(
                        effect.sessionId, effect.recordId, effect.taskKey?.ver,
                    )
                }
            }
        }
    }
}
