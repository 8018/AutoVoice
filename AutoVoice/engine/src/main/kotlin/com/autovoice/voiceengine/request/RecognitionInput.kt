package com.autovoice.voiceengine.request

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
    @Volatile private var activeCapture: Capture? = null
    @Volatile private var capturePermit: RecognitionGate.InputPermit? = null
    @Volatile private var streamingTurnId: String = ""
    /** Realtime feed has its own admission epoch; reopening recognition cannot revive an old chat. */
    private val realtimeInputLock = Any()
    private var realtimeRecordId = ""
    private var realtimePermit: RecognitionGate.InputPermit? = null

    fun close() {
        synchronized(realtimeInputLock) {
            recognitionGate.stopRecognition()
            realtimePermit = null
            realtimeChat?.finishRealtimeChat()
        }
        capturePermit = null
    }

    fun closeStoppedInputs(doa: Int) {
        synchronized(realtimeInputLock) {
            if (realtimePermit != null && !recognitionGate.accepts(realtimePermit)) {
                realtimePermit = null
                realtimeChat?.finishRealtimeChat()
            }
        }
        if (doa == 0 || capturePermit?.doa == doa) {
            capturePermit = null
            streamingCloud?.stopUnfinalizedStreamingTurn(streamingTurnId)
        }
    }

    fun onListeningStart(interruptPlayback: Boolean = true, doa: Int = MONO_INPUT_ZONE) {
        val capture = Capture(UUID.randomUUID().toString(), doa)
        val captureId = capture.recordId
        activeCapture = capture
        currentUtteranceId = captureId
        // A callback may stop and reopen recognition before capture registration finishes.
        val originalPermit = recognitionGate.admitInput(doa)
        capturePermit = originalPermit
        streamingTurnId = ""
        turnSegmentCount = 0
        turnSegmentsTotalMs = 0L
        awaitingVadStart = true
        events().onCapture(CaptureEvent.Started(capture, interruptPlayback))
        if (currentUtteranceId != captureId) return
        onStarted(captureId)
        if (currentUtteranceId != captureId || capturePermit !== originalPermit) return
        candidates.onCloudAvailable()
        candidates.beginCapture(captureId, doa) { recognitionGate.accepts(originalPermit) }
    }

    fun onVadStart() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (!candidates.isCapturing(currentUtteranceId)) return
        awaitingVadStart = false
        val capture = activeCapture ?: return
        events().onCapture(CaptureEvent.Opened(capture))
        onVad(true)
        if (currentUtteranceId != capture.recordId || !recognitionGate.accepts(capturePermit)) return
        streamingTurnId = capture.recordId
        streamingCloud?.beginStreamingTurn(capture.recordId, capture.doa)
    }

    fun onVadEnd() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (currentUtteranceId.isBlank() || awaitingVadStart) return
        onVad(false)
    }

    fun appendStreamingCloudAudio(pcm: ByteArray) {
        if (pcm.isNotEmpty() && recognitionGate.accepts(capturePermit)) streamingCloud?.appendStreamingAudio(pcm)
    }

    fun finishStreamingCloudAudio() {
        if (recognitionGate.accepts(capturePermit)) streamingCloud?.finishStreamingTurn(currentUtteranceId)
        else streamingCloud?.cancelStreamingTurn(currentUtteranceId)
    }

    fun cancelStreamingCloudAudio() {
        streamingCloud?.cancelStreamingTurn(streamingTurnId)
        streamingTurnId = ""
    }

    fun onCloudSegment(segment: ByteArray) {
        if (!recognitionGate.accepts(capturePermit)) return
        if (candidates.appendCloudSegment(currentUtteranceId, segment)) {
            turnSegmentCount += 1
            turnSegmentsTotalMs += durationMs(segment.size)
        }
    }

    fun onTurnSegment(segment: ByteArray) {
        if (!recognitionGate.accepts(capturePermit)) {
            candidates.cancelCapture(currentUtteranceId)
            return
        }
        val capture = activeCapture ?: return
        val captureId = capture.recordId
        if (currentUtteranceId != captureId) return
        events().onCapture(CaptureEvent.Opened(capture))
        onAudio(captureId, segment, turnSegmentCount + 1, turnSegmentsTotalMs + durationMs(segment.size))
        candidates.submitTurn(captureId, segment) { events().onCapture(CaptureEvent.Finalized(capture)) }
    }

    fun startRealtimeChat(doa: Int = MONO_INPUT_ZONE) {
        val permit = synchronized(realtimeInputLock) {
            recognitionGate.admitInput(doa)?.also {
                realtimePermit = it
                realtimeRecordId = UUID.randomUUID().toString()
            }
        } ?: return
        // Begin synchronously through the first suspension so finish/stop cannot be overtaken
        // by a start coroutine that was merely queued on another dispatcher.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!synchronized(realtimeInputLock) {
                    realtimePermit === permit && recognitionGate.accepts(permit)
                }) return@launch
            runCatching { realtimeChat?.startRealtimeChat() }
                .onFailure { onFailure("start realtime chat failed", it) }
        }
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
        synchronized(realtimeInputLock) {
            realtimePermit = null
            realtimeChat?.finishRealtimeChat()
        }
    }

    private fun durationMs(bytes: Int): Long = bytes * 1000L / 32_000

    fun onListeningStop() {
        val id = currentUtteranceId
        capturePermit = null
        activeCapture?.let { events().onCapture(CaptureEvent.Cancelled(it)) }
        if (candidates.cancelCapture(id)) onRejected(id)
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
        return candidates.onTranscript(turnId, source, AsrResult(text, final), events()::onRecognized)
    }
}
