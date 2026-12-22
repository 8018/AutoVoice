package com.autovoice.voiceengine.request

import com.autovoice.voiceengine.api.ChatSignal

import com.autovoice.voicecore.AsrResult
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.Capture
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** Owns capture and realtime permits independently of dialogue admission. */
class RecognitionInput(
    private val candidates: CandidateCoordinator,
    private val recognitionGate: RecognitionGate,
    private val streamingCloud: StreamingCloudRunner?,
    private val realtimeChat: RealtimeChatRunner?,
    private val scope: CoroutineScope,
    private val events: () -> EngineEvents,
    private val onStarted: (String) -> Unit,
    private val onVad: (Boolean) -> Unit,
    private val onAudio: (String, ByteArray, Int, Long) -> Unit,
    private val onRejected: (String) -> Unit,
    private val onFailure: (String, Throwable) -> Unit,
    /** Telemetry 2.0: called with the realtime record id when a realtime chat capture starts. */
    private val onRealtimeStarted: (String) -> Unit = {},
    /** Telemetry 2.0: called when the realtime chat capture ends (after its record id is cleared). */
    private val onRealtimeFinished: (String) -> Unit = {},
) {
    /** Correlation used by gateway requests and capture callbacks for the current input. */
    @Volatile var currentUtteranceId: String = ""
        private set

    fun onWake() { currentUtteranceId = "" }
    fun onTextAccepted(requestId: String) { currentUtteranceId = requestId }

    private var turnSegmentCount = 0
    private var turnSegmentsTotalMs = 0L

    @Volatile
    private var awaitingVadStart = true

    /** Input permit is invalidated by stopRecognition; completed NLU output is intentionally not gated here. */
    private val captureLock = Any()
    @Volatile private var activeCapture: Capture? = null
    @Volatile private var capturePermit: RecognitionGate.InputPermit? = null
    private val streamingTurns = mutableMapOf<RecognitionGate.InputPermit, CandidateCoordinator.CaptureRequest>()
    /** Realtime feed has its own admission epoch; reopening recognition cannot revive an old chat. */
    private val realtimeInputLock = Any()
    private var realtimeRecordId = ""
    private var realtimePermit: RecognitionGate.InputPermit? = null
    private var realtimeStart: Job? = null
    private var realtimeSignal: ((ChatSignal) -> Unit)? = null

    fun close() {
        synchronized(realtimeInputLock) {
            recognitionGate.stopRecognition()
            finishRealtimeChat()
        }
        synchronized(captureLock) {
            capturePermit = null
            streamingTurns.clear()
        }
    }

    fun closeStoppedInputs(permit: RecognitionGate.InputPermit) {
        synchronized(realtimeInputLock) {
            if (realtimePermit === permit) {
                finishRealtimeChat()
            }
        }
        val (captureId, stream) = synchronized(captureLock) {
            val captureId = if (capturePermit === permit) {
                capturePermit = null
                activeCapture?.recordId
            } else null
            captureId to streamingTurns.remove(permit)
        }
        if (captureId != null) candidates.cancelCapture(captureId)
        if (stream != null && !stream.cloudSubmitted) streamingCloud?.cancelStreamingTurn(stream.id)
    }

    fun onListeningStart(interruptPlayback: Boolean = true, doa: Int = MONO_INPUT_ZONE) {
        val capture = Capture(UUID.randomUUID().toString(), doa)
        val captureId = capture.recordId
        val (originalPermit, supersededStream) = synchronized(captureLock) {
            activeCapture = capture
            currentUtteranceId = captureId
            turnSegmentCount = 0
            turnSegmentsTotalMs = 0L
            awaitingVadStart = true
            val permit = recognitionGate.admitInput(doa)
            capturePermit = permit
            permit to permit?.let(streamingTurns::remove)
        }
        if (supersededStream != null) {
            candidates.cancelCapture(supersededStream.id)
            if (!supersededStream.cloudSubmitted) streamingCloud?.cancelStreamingTurn(supersededStream.id)
        }
        events().onCapture(CaptureEvent.Started(capture, interruptPlayback))
        if (currentUtteranceId != captureId) return
        onStarted(captureId)
        synchronized(captureLock) {
            if (currentUtteranceId != captureId || capturePermit !== originalPermit) return
            candidates.onCloudAvailable()
            candidates.beginCapture(captureId, doa) { recognitionGate.accepts(originalPermit) }
        }
    }

    fun onVadStart() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (!candidates.isCapturing(currentUtteranceId)) return
        awaitingVadStart = false
        val capture = activeCapture ?: return
        events().onCapture(CaptureEvent.Opened(capture))
        onVad(true)
        synchronized(captureLock) {
            val permit = capturePermit ?: return
            if (currentUtteranceId != capture.recordId || !recognitionGate.accepts(permit)) return
            streamingTurns[permit] = candidates.streamingCapture(capture.recordId) ?: return
            streamingCloud?.beginStreamingTurn(capture.recordId, capture.doa)
        }
    }

    fun onVadEnd() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (currentUtteranceId.isBlank() || awaitingVadStart) return
        onVad(false)
    }

    fun appendStreamingCloudAudio(pcm: ByteArray) {
        synchronized(captureLock) {
            val permit = capturePermit ?: return
            if (pcm.isNotEmpty() && streamingTurns[permit]?.id == currentUtteranceId && recognitionGate.accepts(permit)) {
                streamingCloud?.appendStreamingAudio(pcm)
            }
        }
    }

    fun finishStreamingCloudAudio() {
        synchronized(captureLock) {
            val permit = capturePermit ?: return
            val stream = streamingTurns[permit] ?: return
            if (stream.id != currentUtteranceId || !recognitionGate.accepts(permit)) return
            streamingCloud?.finishStreamingTurn(stream.id) { stream.cloudSubmitted }
        }
    }

    fun cancelStreamingCloudAudio() {
        val id = synchronized(captureLock) {
            val permit = capturePermit ?: return
            if (streamingTurns[permit]?.id != currentUtteranceId) return
            streamingTurns.remove(permit)?.id
        }
        if (id != null) streamingCloud?.cancelStreamingTurn(id)
    }

    fun onCloudSegment(segment: ByteArray) {
        synchronized(captureLock) {
            if (!recognitionGate.accepts(capturePermit)) return
            if (candidates.appendCloudSegment(currentUtteranceId, segment)) {
                turnSegmentCount += 1
                turnSegmentsTotalMs += durationMs(segment.size)
            }
        }
    }

    fun onTurnSegment(segment: ByteArray) {
        val capture = activeCapture ?: return
        val captureId = capture.recordId
        if (!recognitionGate.accepts(capturePermit)) {
            candidates.cancelCapture(captureId)
            return
        }
        if (currentUtteranceId != captureId) return
        events().onCapture(CaptureEvent.Opened(capture))
        onAudio(captureId, segment, turnSegmentCount + 1, turnSegmentsTotalMs + durationMs(segment.size))
        candidates.submitTurn(captureId, segment) { events().onCapture(CaptureEvent.Finalized(capture)) }
    }

    fun startRealtimeChat(doa: Int = MONO_INPUT_ZONE, signal: (ChatSignal) -> Unit = {}) {
        var startedRecordId: String? = null
        synchronized(realtimeInputLock) {
            val permit = recognitionGate.admitInput(doa) ?: return signal(ChatSignal.FAILED)
            if (realtimePermit != null && realtimePermit !== permit) finishRealtimeChat()
            realtimePermit = permit
            realtimeSignal = signal
            realtimeRecordId = UUID.randomUUID().toString()
            startedRecordId = realtimeRecordId
            // Install the chat before a concurrent stop can supersede its connection attempt.
            realtimeStart = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    checkNotNull(realtimeChat).startRealtimeChat(
                        { signal(ChatSignal.FAILED) }, { signal(ChatSignal.SPEECH) })
                    signal(ChatSignal.READY)
                } catch (failure: Exception) {
                    signal(ChatSignal.FAILED)
                    if (failure !is kotlinx.coroutines.CancellationException) onFailure("start realtime chat failed", failure)
                }
            }
        }
        startedRecordId?.let(onRealtimeStarted)
    }

    fun appendRealtimeChatAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(realtimeInputLock) {
            if (realtimePermit == null || !recognitionGate.accepts(realtimePermit)) return
            runCatching { realtimeChat?.appendRealtimeAudio(pcm) }
                .onFailure { onFailure("append realtime audio failed", it) }
        }
    }

    fun finishRealtimeChat() {
        var finishedRecordId: String? = null
        synchronized(realtimeInputLock) {
            finishedRecordId = realtimeRecordId.takeIf { it.isNotBlank() && realtimePermit != null }
            realtimeRecordId = ""
            realtimePermit = null
            // Revocation may originate from the engine rather than the microphone router.
            realtimeSignal?.invoke(ChatSignal.FAILED)
            realtimeSignal = null
            realtimeStart?.cancel()
            realtimeStart = null
            realtimeChat?.finishRealtimeChat()
        }
        finishedRecordId?.let(onRealtimeFinished)
    }

    private fun durationMs(bytes: Int): Long = bytes * 1000L / 32_000

    fun onListeningStop() {
        val (capture, stream) = synchronized(captureLock) {
            val capture = activeCapture ?: return
            val stream = capturePermit?.let(streamingTurns::remove)
            capturePermit = null
            capture to stream
        }
        events().onCapture(CaptureEvent.Cancelled(capture))
        val cancelled = candidates.cancelCapture(capture.recordId)
        if (stream != null && !stream.cloudSubmitted) streamingCloud?.cancelStreamingTurn(stream.id)
        if (cancelled) onRejected(capture.recordId)
    }

    /** ASR recognition updates are independent of semantic arbitration. */
    fun onRecognized(turnId: String, text: String, final: Boolean, source: RecognitionSource): Boolean {
        if (turnId.isEmpty()) {
            // The realtime channel owns its continuous transcript, outside ordinary capture turns.
            return synchronized(realtimeInputLock) {
                if (!recognitionGate.accepts(realtimePermit)) return@synchronized false
                val doa = realtimePermit?.doa ?: return@synchronized false
                events().onRecognized(AsrEvent(realtimeRecordId, doa, source, text, final, realtime = true))
                true
            }
        }
        val accepted = candidates.onTranscript(turnId, source, AsrResult(text, final), events()::onRecognized)
        if (accepted && final && source == RecognitionSource.CLOUD) {
            events().onAsrTurnEstablished(turnId, source)
        }
        return accepted
    }
}
