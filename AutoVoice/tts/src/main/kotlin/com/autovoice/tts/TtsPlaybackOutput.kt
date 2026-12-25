package com.autovoice.tts
import com.autovoice.tts.api.*

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.StreamingAudioReply
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class PlaybackIdentity(val turnId: String, val playbackId: String = UUID.randomUUID().toString()) {
    fun payload(): Map<String, Any?> = mapOf("turnId" to turnId, "playbackId" to playbackId)
}

/** Android/audio-platform adapter. Generation, cache and playback coordination stay in :tts. */
fun interface TtsPlaybackDriver {
    fun play(reply: AudioReply, identity: PlaybackIdentity)

    suspend fun playStream(reply: StreamingAudioReply, identity: PlaybackIdentity) {
        val pcm = ByteArrayOutputStream()
        for (chunk in reply.chunks) pcm.write(chunk)
        val end = reply.completion.await()
        play(AudioReply("audio/pcm", pcm.toByteArray(), end.speakText, end.intent, end.asrText), identity)
    }

    fun stop() = Unit
    fun close() = stop()
}

/** Driver events are wired at composition time and kept outside the DM interface. */
interface TtsPlaybackOutput : TtsOutput {
    fun narrate(turnId: String, sentence: String?)
    fun acceptPlaybackEvent(stage: String, level: String, payload: Map<String, Any?>)
}

fun createTtsOutput(
    synthesizer: TtsSynthesizer,
    cacheDir: File?,
    driver: TtsPlaybackDriver,
    scope: CoroutineScope,
    isCurrentTurn: (String) -> Boolean,
    isCurrentRealtime: (RealtimePlaybackToken) -> Boolean = { false },
    events: TtsEventSink = TtsEventSink { _, _, _ -> },
    onPlaybackStage: (PlaybackIdentity, PlaybackStage) -> Unit = { _, _ -> },
    onEmptyOutput: (String) -> Unit = {},
    prepareTimeoutMs: Long = PlaybackTimeouts.PREPARE_MS,
): TtsPlaybackOutput {
    val service = createTtsService(synthesizer, cacheDir, events)
    return DefaultTtsOutput(
        service, PlaybackCoordinator(driver, events, onPlaybackStage, scope, prepareTimeoutMs), scope,
        isCurrentTurn, isCurrentRealtime, events, onEmptyOutput,
    )
}

private class DefaultTtsOutput(
    private val service: TtsService,
    private val playback: PlaybackCoordinator,
    private val scope: CoroutineScope,
    private val isCurrentTurn: (String) -> Boolean,
    private val isCurrentRealtime: (RealtimePlaybackToken) -> Boolean,
    private val events: TtsEventSink,
    private val onEmptyOutput: (String) -> Unit,
) : TtsPlaybackOutput {
    override val speaking = playback.speaking

    override fun narrate(turnId: String, sentence: String?) {
        if (sentence == null) return playback.revokeGuide(turnId)
        if (!isCurrentTurn(turnId) || sentence.isBlank()) return
        if (com.autovoice.safety.ContentRules.classify(sentence) != null) return playback.revokeGuide(turnId)
        playback.enqueueGuide(turnId) { identity -> synthesize(identity, sentence, guide = true) }
    }

    override fun speak(turnId: String, text: String) {
        if (!isCurrentTurn(turnId)) return
        if (text.isBlank()) return onEmptyOutput(turnId)
        val reviewed = com.autovoice.safety.ContentRules.forSpeech(text)
        synthesize(playback.prepare(turnId), reviewed)
    }

    private fun synthesize(identity: PlaybackIdentity, reviewed: String, guide: Boolean = false) {
        val turnId = identity.turnId
        events.emit("tts_play_request", "info", mapOf("turnId" to turnId, "text" to reviewed))
        scope.launch {
            if (guide && !playback.trackGuide(identity, coroutineContext[Job])) return@launch
            if (!isCurrentTurn(turnId)) return@launch playback.abandon(identity)
            try {
                var streamed = false
                val audio = service.forPlayback(reviewed, turnId) { stream ->
                    streamed = true
                    if (isCurrentTurn(turnId)) playback.playStream(identity, stream)
                    else playback.abandon(identity)
                }
                if (streamed) return@launch // complete PCM is for cache only
                if (!isCurrentTurn(turnId)) playback.abandon(identity)
                else if (audio != null) playback.play(identity, audio)
                else playback.failed(identity, IllegalStateException("语音合成失败，请查看文字回复"))
            } catch (cancelled: CancellationException) {
                playback.abandon(identity)
                throw cancelled
            } catch (error: Throwable) {
                playback.failed(identity, error)
            }
        }
    }

    override fun play(turnId: String, reply: AudioReply) {
        if (isCurrentTurn(turnId)) playback.play(playback.prepare(turnId), reply)
    }

    override fun playStream(
        turnId: String,
        reply: StreamingAudioReply,
        onComplete: (AudioStreamEnd) -> Unit,
    ) = playStreamOwned(turnId, reply, { isCurrentTurn(turnId) }, onComplete)

    override fun playRealtimeStream(
        token: RealtimePlaybackToken,
        reply: StreamingAudioReply,
        onComplete: (AudioStreamEnd) -> Unit,
    ) = playStreamOwned(token.playbackOwner, reply, { isCurrentRealtime(token) }, onComplete)

    private fun playStreamOwned(
        ownerId: String,
        reply: StreamingAudioReply,
        isActive: () -> Boolean,
        onComplete: (AudioStreamEnd) -> Unit,
    ) {
        scope.launch {
            if (!isActive()) return@launch
            val identity = playback.prepare(ownerId)
            playback.markStreamPending(identity)
            val playing = launch { playback.playStream(identity, reply) }
            val end = try {
                reply.completion.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // completion is the semantic end of a streaming response. Some playback drivers
                // consume chunks without awaiting it, so this failure must explicitly close the
                // playback identity and dialogue state instead of relying on the driver to fail.
                playback.streamFailed(identity, error)
                playing.cancel()
                playing.join()
                return@launch
            }
            try {
                if (isActive()) onComplete(end)
                playback.streamCompleted(identity)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                playback.streamFailed(identity, error)
                playing.cancel()
            }
            playing.join()
        }
    }

    override fun stop(reason: PlaybackInterruptionReason) = playback.stop(reason)

    override fun acceptPlaybackEvent(stage: String, level: String, payload: Map<String, Any?>) =
        playback.accept(stage, level, payload)
}

private class PlaybackCoordinator(
    private val driver: TtsPlaybackDriver,
    private val events: TtsEventSink,
    private val stageListener: (PlaybackIdentity, PlaybackStage) -> Unit,
    private val scope: CoroutineScope,
    private val prepareTimeoutMs: Long,
) {
    private var current: PlaybackIdentity? = null
    private val mutableSpeaking = MutableStateFlow(false)
    val speaking = mutableSpeaking.asStateFlow()
    private var started = false
    private var streamJob: Job? = null
    private var preparationWatchdog: Job? = null
    private var streamCompletionPending = false
    private var bufferedStreamEnd: Pair<PlaybackStage, String>? = null
    private val driverLock = Any()
    private val narration = ArrayDeque<(PlaybackIdentity) -> Unit>()
    private var guideTurn: String? = null
    private var revokedGuide: String? = null

    @Synchronized fun trackGuide(identity: PlaybackIdentity, job: Job?): Boolean {
        if (current != identity || revokedGuide == identity.turnId) return false
        streamJob = job
        return true
    }

    fun enqueueGuide(turn: String, start: (PlaybackIdentity) -> Unit) {
        synchronized(driverLock) {
            val first = synchronized(this) {
                if (revokedGuide == turn || (current != null && current?.turnId != turn)) return
                if (guideTurn != turn) narration.clear()
                guideTurn = turn
                narration.addLast(start)
                if (current != null) return
                narration.removeFirst()
            }
            first(prepare(turn))
        }
    }

    fun revokeGuide(turn: String) {
        synchronized(driverLock) {
            synchronized(this) {
                revokedGuide = turn
                if (guideTurn == turn) narration.clear()
                if (current?.turnId != turn) return
            }
            stop(PlaybackInterruptionReason.STOP_ONLY)
        }
    }

    fun prepare(turnId: String): PlaybackIdentity {
        val next = PlaybackIdentity(turnId)
        synchronized(driverLock) {
            val previous = synchronized(this) {
                if (guideTurn != turnId) {
                    narration.clear()
                    guideTurn = null
                }
                val value = Triple(current, started, streamJob)
                preparationWatchdog?.cancel()
                current = next
                mutableSpeaking.value = false
                started = false
                streamJob = null
                streamCompletionPending = false
                bufferedStreamEnd = null
                preparationWatchdog = scope.launch {
                    delay(prepareTimeoutMs)
                    failed(next, IllegalStateException("playback did not start within ${prepareTimeoutMs}ms"))
                }
                value
            }
            previous.third?.cancel()
            if (previous.first != null) driver.stop()
            if (previous.first != null && previous.second) emit(
                previous.first!!, PlaybackStage.INTERRUPTED, "warn",
                previous.first!!.payload() + ("reason" to PlaybackInterruptionReason.REPLACED_OUTPUT.wire),
            )
        }
        return next
    }

    fun play(identity: PlaybackIdentity, reply: AudioReply) {
        try {
            synchronized(driverLock) {
                if (!synchronized(this) { current == identity }) return
                driver.play(reply, identity)
            }
        } catch (error: Exception) {
            failed(identity, error)
        }
    }

    suspend fun playStream(identity: PlaybackIdentity, reply: StreamingAudioReply) {
        val job = currentCoroutineContext()[Job]
        synchronized(this) {
            if (current != identity) return
            streamJob = job
        }
        try {
            driver.playStream(reply, identity)
        } catch (cancelled: CancellationException) {
            accept("interrupted", "warn", identity.payload())
            throw cancelled
        } catch (error: Exception) {
            failed(identity, error)
        } finally {
            synchronized(this) { if (streamJob === job) streamJob = null }
        }
    }

    fun failed(identity: PlaybackIdentity, error: Throwable) =
        accept("failed", "error", identity.payload() + ("error" to error.toString()))

    fun markStreamPending(identity: PlaybackIdentity) = synchronized(this) {
        if (current == identity) streamCompletionPending = true
    }

    fun abandon(identity: PlaybackIdentity) = synchronized(this) {
        if (current != identity) return
        current = null
        mutableSpeaking.value = false
        started = false
        streamCompletionPending = false
        bufferedStreamEnd = null
        preparationWatchdog?.cancel()
        preparationWatchdog = null
    }

    /** A playback completion may precede the semantic end frame; release it only afterwards. */
    fun streamCompleted(identity: PlaybackIdentity) {
        val buffered = synchronized(this) {
            if (current != identity) return
            streamCompletionPending = false
            bufferedStreamEnd.also { bufferedStreamEnd = null }
        }
        if (buffered != null) accept(buffered.first.wire, buffered.second, identity.payload())
    }

    fun streamFailed(identity: PlaybackIdentity, error: Throwable) {
        synchronized(this) {
            if (current != identity) return
            streamCompletionPending = false
            bufferedStreamEnd = null
        }
        failed(identity, error)
    }

    fun accept(stage: String, level: String, payload: Map<String, Any?>) {
        val event = synchronized(this) {
            val identity = current ?: return
            if (payload["playbackId"] != identity.playbackId || payload["turnId"] != identity.turnId) return
            val kind = PlaybackStage.entries.firstOrNull { it.wire == stage } ?: return
            if (kind == PlaybackStage.STARTED) {
                if (started) return
                started = true
                mutableSpeaking.value = true
                preparationWatchdog?.cancel()
                preparationWatchdog = null
            } else if (kind == PlaybackStage.COMPLETED && streamCompletionPending) {
                mutableSpeaking.value = false
                if (bufferedStreamEnd == null) bufferedStreamEnd = kind to level
                return
            } else {
                current = null
                mutableSpeaking.value = false
                started = false
                preparationWatchdog?.cancel()
                preparationWatchdog = null
                streamCompletionPending = false
                bufferedStreamEnd = null
            }
            identity to kind
        }
        val normalized = if (event.second == PlaybackStage.INTERRUPTED && "reason" !in payload) {
            payload + ("reason" to PlaybackInterruptionReason.DRIVER_INTERRUPTED.wire)
        } else payload
        if (event.second == PlaybackStage.COMPLETED) {
            synchronized(driverLock) {
                val next = synchronized(this) {
                    if (guideTurn == event.first.turnId && current == null) narration.removeFirstOrNull() else null
                }
                if (next != null) {
                    next(prepare(event.first.turnId))
                    return
                }
            }
        } else if (event.second != PlaybackStage.STARTED) {
            synchronized(this) {
                if (guideTurn == event.first.turnId) {
                    revokedGuide = guideTurn
                    narration.clear()
                }
            }
        }
        emit(event.first, event.second, level, normalized)
    }

    fun stop(reason: PlaybackInterruptionReason) {
        synchronized(driverLock) {
            val previous = synchronized(this) {
                guideTurn?.let { revokedGuide = it }
                narration.clear()
                val value = Triple(current, started, streamJob)
                current = null
                mutableSpeaking.value = false
                started = false
                streamJob = null
                preparationWatchdog?.cancel()
                preparationWatchdog = null
                streamCompletionPending = false
                bufferedStreamEnd = null
                value
            }
            previous.third?.cancel()
            driver.stop()
            if (previous.first != null && previous.second) emit(
                previous.first!!, PlaybackStage.INTERRUPTED, "warn",
                previous.first!!.payload() + ("reason" to reason.wire),
            )
        }
    }

    private fun emit(
        identity: PlaybackIdentity,
        stage: PlaybackStage,
        level: String,
        payload: Map<String, Any?> = identity.payload(),
    ) {
        val event = when (stage) {
            PlaybackStage.STARTED -> "tts_play_start"
            PlaybackStage.INTERRUPTED -> "tts_play_interrupted"
            PlaybackStage.COMPLETED, PlaybackStage.FAILED -> "tts_play_end"
        }
        val base = payload + mapOf("source" to "network", "event" to stage.wire)
        val enriched = if (stage == PlaybackStage.INTERRUPTED) {
            // A new user turn interrupts playback (barge-in); every other stop is system-preempted.
            val bargeInType = if (payload["reason"] == PlaybackInterruptionReason.NEW_TURN.wire) {
                "user_barge_in"
            } else {
                "system_preempted"
            }
            base + ("bargeInType" to bargeInType)
        } else {
            base
        }
        events.emit(event, level, enriched)
        stageListener(identity, stage)
    }
}
