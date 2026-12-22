package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.ChatSignal

import android.util.Log
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.TelemetrySchemaV2
import com.autovoice.common.telemetry.TelemetryStages
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.*
import com.autovoice.voiceengine.arbiter.SemanticArbitration
import com.autovoice.voiceengine.request.*
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

internal class SpeechPipeline(
    cfg: DemoConfig,
    arbiter: SemanticArbitration,
    private val telemetry: TelemetryClient,
    private val networkAvailable: () -> Boolean,
    local: LocalChainRunner,
    cloud: CloudRunner,
    scope: CoroutineScope,
    private val events: () -> EngineEvents,
    recognitionGate: RecognitionGate = RecognitionGate(),
    private val debugBuild: Boolean = false,
    private val onTurnStarted: (String) -> Unit = {},
    onTurnConfirmed: (String) -> Unit = {},
    onCloudWon: (String) -> Unit = {},
    streamingCloud: StreamingCloudRunner? = cloud as? StreamingCloudRunner,
    emitsUnrecognizedOnEmptyTurn: Boolean = cfg.frontend == "webrtc.apm",
) : EngineDialogueControl, EngineTextControl, AutoCloseable {
    private val engineEvents: EngineEvents get() = events()
    private val realtimeChat = cloud as? RealtimeChatRunner
    @Volatile var weakNetwork = false
    val currentUtteranceId: String get() = input.currentUtteranceId
    /** Entry type for the capture that onStarted is about to open (button/wake/followup/...). */
    @Volatile private var pendingEntryType: String = "button"
    private val candidates: CandidateCoordinator
    private val input: RecognitionInput

    init {
        candidates = CandidateCoordinator(
            cfg = cfg,
            arbiter = arbiter,
            local = local,
            cloud = object : CloudRunner {
                override suspend fun run(segment: ByteArray): Reply = run(segment, currentUtteranceId)

                override suspend fun run(segment: ByteArray, utteranceId: String): Reply {
                    // 弱网调试（仅 debug 构建）：云端链启动前人为延迟，让云端错过 cloudWaitMs
                    if (weakNetwork && debugBuild) delay(WEAK_NETWORK_DELAY_MS)
                    return cloud.run(segment, utteranceId)
                }
            },
            resultListener = object : ResultListener {
                override fun onResult(utteranceId: String, winner: com.autovoice.voiceengine.api.EngineResult) =
                    engineEvents.onTurnResult(utteranceId, winner)
                override fun onAudioResult(utteranceId: String, winner: com.autovoice.voiceengine.api.EngineResult, doa: Int) =
                    engineEvents.onAudioResult(utteranceId, winner, doa)
            },
            recognitionGate = recognitionGate,
            onRecognitionStopped = { closeStoppedInputs(it) },
            onTurnConfirmed = { turnId ->
                streamingCloud?.commitStreamingTurn(turnId)
                onTurnConfirmed(turnId)
            },
            onReplyCaption = ::onReplyCaption,
            onReleaseReplyText = onCloudWon,
            onTextInputFinalized = ::onTextAccepted,
            cloudText = cloud as? CloudTextNluEngine,
            onLocalAdmissionPressure = { id -> telemetry.recordFor(id,"local_admission_pressure","warn",
                mapOf("reason" to "local_request_capacity")) },
            onTurnUnrecognized = if (emitsUnrecognizedOnEmptyTurn) { turnId ->
                engineEvents.onTurnUnrecognized(turnId)
            } else null,
            onTextFailure = { requestId, error ->
                Log.w(TAG, "text NLU request failed: $requestId", error)
                engineEvents.onTextFailure(requestId)
            },
        )
        input = RecognitionInput(
            candidates, recognitionGate, streamingCloud, realtimeChat, scope, { engineEvents },
            onStarted = { id ->
                onTurnStarted(id)
                telemetry.begin(id, pendingEntryType)
                telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "recording_start"))
                if (!networkAvailable()) Log.w(TAG, "activeNetwork unavailable; probing gateway directly")
            },
            onVad = { started ->
                telemetry.record(if (started) TelemetryStages.VAD_START else TelemetryStages.VAD_END, "info", emptyMap())
            },
            onAudio = { id, pcm, count, totalMs ->
                telemetry.recordFor(id, TelemetryStages.VAD, "info", mapOf(
                    "bytes" to pcm.size, "durationMs" to pcm.size * 1000L / 32_000,
                    "segmentCount" to count, "totalMs" to totalMs,
                ))
                telemetry.uploadAudio(id, pcm)
            },
            onRejected = { telemetry.end(it, "capture_rejected") },
            onFailure = { message, error -> Log.w(TAG, message, error) },
            onRealtimeStarted = { id ->
                telemetry.begin(id, "realtime")
                telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "realtime_chat"))
            },
            onRealtimeFinished = { id -> telemetry.end(id, "realtime_finished") },
        )
    }

    override fun close() {
        try { input.close() } finally { candidates.close() }
    }

    fun onWake(keyword: String = "", doa: Int = MONO_INPUT_ZONE) {
        input.onWake()
        engineEvents.onWake(WakeEvent(keyword, doa, UUID.randomUUID().toString()))
    }

    fun onReplyCaption(turnId: String, text: String) {
        // First visible streaming caption is a first-feedback anchor (deduplicated per turn).
        if (turnId.isNotBlank() && text.isNotBlank()) {
            telemetry.recordFor(turnId, TelemetryStages.FIRST_FEEDBACK, "info", mapOf("anchor" to "stream_caption"))
        }
        engineEvents.onReplyCaption(turnId, text)
    }

    private fun onTextAccepted(requestId: String) {
        input.onTextAccepted(requestId)
        onTurnStarted(requestId)
        telemetry.begin(requestId, "text")
        telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "explicit_text"))
        telemetry.record(TelemetryStages.VAD_START, "info", mapOf("source" to "explicit_text", "synthetic" to true))
        telemetry.record(TelemetryStages.VAD_END, "info", mapOf("source" to "explicit_text", "synthetic" to true))
    }

    override fun startRecognition(doa: Int) = candidates.startRecognition(doa)
    override fun restartRecognitionForWake(doa: Int) = candidates.restartRecognitionForWake(doa)
    override fun stopRecognition(doa: Int) = candidates.stopRecognition(doa)
    override fun confirmTurn(recordId: String) = candidates.confirmTurn(recordId)
    override fun releaseReplyText(recordId: String) = candidates.releaseReplyText(recordId)
    override fun reserveText(requestId: String, text: String) = candidates.reserveText(requestId, text)
    override fun commitText(requestId: String) = candidates.commitText(requestId)
    override fun cancelText(requestId: String) = candidates.cancelText(requestId)

    private fun closeStoppedInputs(permit: RecognitionGate.InputPermit) = input.closeStoppedInputs(permit)
    fun localAdmission(requestId: String) = candidates.localAdmission(requestId)
    fun acceptReplyText(id: String, text: String, final: Boolean) = candidates.captions.accept(id, text, final)
    fun resetReplyText(id: String) = candidates.captions.resetText(id)
    fun onCloudUnavailable() = candidates.onCloudUnavailable()

    fun onListeningStart(
        interruptPlayback: Boolean = true,
        doa: Int = MONO_INPUT_ZONE,
        entryType: String = "button",
    ) {
        pendingEntryType = TelemetrySchemaV2.normalizeEntryType(entryType)
        input.onListeningStart(interruptPlayback, doa)
    }

    fun setCloudPending(turnId: String, v: Boolean) = engineEvents.setCloudPending(turnId, v)
    fun onVadStart() = input.onVadStart()
    fun onVadEnd() = input.onVadEnd()
    fun appendStreamingCloudAudio(pcm: ByteArray) = input.appendStreamingCloudAudio(pcm)
    fun finishStreamingCloudAudio() = input.finishStreamingCloudAudio()
    fun cancelStreamingCloudAudio() = input.cancelStreamingCloudAudio()
    fun onCloudSegment(segment: ByteArray) = input.onCloudSegment(segment)
    fun onTurnSegment(segment: ByteArray) = input.onTurnSegment(segment)
    fun startRealtimeChat(doa: Int = MONO_INPUT_ZONE, signal: (ChatSignal) -> Unit = {}) =
        input.startRealtimeChat(doa, signal)
    fun appendRealtimeChatAudio(pcm: ByteArray) = input.appendRealtimeChatAudio(pcm)
    fun finishRealtimeChat() = input.finishRealtimeChat()

    fun onListeningStop() = input.onListeningStop()
    internal fun onRecognized(turnId: String, text: String, final: Boolean, source: RecognitionSource) =
        input.onRecognized(turnId, text, final, source)

    /** A cloud asr_turn_started alone is not evidence. RecognitionInput checks final ASR. */
    internal fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) {
        if (source == RecognitionSource.LOCAL) engineEvents.onAsrTurnEstablished(turnId, source)
    }

    companion object {
        private const val TAG = "VoiceEngine"

        /** 弱网调试 hook 的云端人为延迟（晚于 cloudWaitMs 即本地赢）。 */
        private const val WEAK_NETWORK_DELAY_MS = 3_000L
    }
}
