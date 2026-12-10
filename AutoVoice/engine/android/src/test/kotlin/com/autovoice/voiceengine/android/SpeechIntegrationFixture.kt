package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.request.StreamingCloudRunner
import android.util.Log
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.common.telemetry.TelemetryStages
import com.autovoice.business.OperationId
import com.autovoice.business.BusinessHandler
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.tts.PlaybackStage
import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.arbiter.SemanticArbitration
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.LocalChainRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient

internal class SpeechIntegrationFixture(
    cfg: DemoConfig,
    arbiter: SemanticArbitration,
    private val scope: CoroutineScope,
    private val telemetry: TelemetryClient = TelemetryClient(source = "button", okHttp = OkHttpClient(), baseUrl = "", deviceId = null, scope = scope, enabled = false),
    networkAvailable: () -> Boolean,
    local: LocalChainRunner,
    cloud: CloudRunner,
    private val tts: TtsPlaybackOutput,
    business: BusinessHandler,
    debugBuild: Boolean = false,
    dialogueIdleTimeoutMs: Long = 10_000,
    onCloudPending: (Boolean) -> Unit = {},
    onCloudWon: (String) -> Unit = {},
    onLocalRecognized: (String?) -> Unit = {},
    streamingCloud: StreamingCloudRunner? = null,
) {
    private val recognitionGate = RecognitionGate()
    private val pipeline = SpeechPipeline(cfg, arbiter, telemetry, networkAvailable, local, cloud, scope,
        { voiceBusiness }, recognitionGate = recognitionGate, debugBuild = debugBuild, onCloudWon = onCloudWon, streamingCloud = streamingCloud)
    var weakNetwork: Boolean
        get() = pipeline.weakNetwork
        set(value) { pipeline.weakNetwork = value }
    val currentUtteranceId get() = pipeline.currentUtteranceId
    val onTtsPlayEvent = tts::acceptPlaybackEvent
    private lateinit var voiceBusiness: VoiceBusinessService
    val conversation get() = voiceBusiness.conversation
    init {
        voiceBusiness = VoiceBusinessService(
            tts = tts,
            business = business,
            scope = scope,
            dialogueIdleTimeoutMs = dialogueIdleTimeoutMs,
            engine = object :
                com.autovoice.voiceengine.api.EngineDialoguePort,
                com.autovoice.voiceengine.api.EngineDialogueControl by pipeline,
                com.autovoice.voiceengine.api.EngineTextControl by pipeline {
                override fun setRoute(route: com.autovoice.voiceengine.api.MicrophoneRoute) = Unit
                override fun registerRecognitionListener(listener: com.autovoice.voiceengine.api.RecognitionListener) =
                    com.autovoice.voiceengine.api.Registration {}
                override fun registerSemanticListener(listener: com.autovoice.voiceengine.api.SemanticListener) =
                    com.autovoice.voiceengine.api.Registration {}
            },
            onExecution = { turnId, intent, result ->
                telemetry.recordFor(
                    turnId,
                    TelemetryStages.EXECUTE,
                    "info",
                    mapOf(
                        "intent" to "${intent.domain}/${intent.intent}",
                        "operationId" to OperationId.from(intent)?.id,
                        "result" to result.status.name.lowercase(),
                        "speakText" to (result.speakText ?: ""),
                    ),
                )
            },
            onExecutionFailure = { turnId ->
                telemetry.recordFor(turnId, TelemetryStages.EXECUTE, "warn", mapOf("result" to "failed"))
            },
            onRecognizedText = onLocalRecognized,
            onCloudPending = onCloudPending,
            finishOpenRounds = telemetry::finishOpenRounds,
            endRound = telemetry::end,
            onDialogueIdleTimeout = { snapshot ->
                Log.i(TAG, "对话状态停留 ${dialogueIdleTimeoutMs}ms，退出对话（state=${snapshot.state}）")
            },
        )
    }

    fun close() {
        pipeline.close()
        voiceBusiness.close()
        telemetry.finishOpenRounds("engine_closed")
        telemetry.close()
        scope.cancel()
    }

    /** 统一停止当前输出；用于 realtime 对端确认用户开始说话等非普通新轮入口。 */
    fun stopPlayback() = voiceBusiness.stopPlayback()

    val playbackSpeaking get() = tts.speaking

    /** Ends the current interaction locally. Candidate producers may finish, but become stale. */
    fun exitCurrentDialogue() = voiceBusiness.exitCurrentDialogue()

    /** Called only by :tts after playback identity validation. */
    internal fun onPlaybackLifecycle(turnId: String, stage: PlaybackStage) =
        voiceBusiness.onPlaybackLifecycle(turnId, stage)


    fun onWake(keyword: String = "", doa: Int = MONO_INPUT_ZONE) = pipeline.onWake(keyword, doa)
    fun submitText(text: String) = voiceBusiness.submitText(text)
    fun onReplyCaption(turnId: String, text: String) = pipeline.onReplyCaption(turnId, text)
    fun startRecognition(doa: Int) = pipeline.startRecognition(doa)
    fun stopRecognition(doa: Int) = pipeline.stopRecognition(doa)
    val recognitionEnabled get() = recognitionGate.recognitionEnabled
    fun onCloudUnavailable() = pipeline.onCloudUnavailable()
    fun dismissFollowUp(interactionId: String, originTurnId: String) =
        voiceBusiness.dismissFollowUp(interactionId, originTurnId)

    fun onFollowUpExpired(interactionId: String, expected: DialogueSnapshot? = null) =
        voiceBusiness.onFollowUpExpired(interactionId, expected)

    fun onInteractionExpired(interactionId: String) = voiceBusiness.onInteractionExpired(interactionId)

    fun resetDialogue() = voiceBusiness.resetDialogue()

    fun onListeningStart(interruptPlayback: Boolean = true, doa: Int = MONO_INPUT_ZONE) =
        pipeline.onListeningStart(interruptPlayback, doa)

    fun setCloudPending(v: Boolean) = setCloudPending(currentUtteranceId, v)
    fun setCloudPending(turnId: String, v: Boolean) = voiceBusiness.setCloudPending(turnId, v)
    fun onVadStart() = pipeline.onVadStart()
    fun onVadEnd() = pipeline.onVadEnd()
    fun appendStreamingCloudAudio(pcm: ByteArray) = pipeline.appendStreamingCloudAudio(pcm)
    fun finishStreamingCloudAudio() = pipeline.finishStreamingCloudAudio()
    fun cancelStreamingCloudAudio() = pipeline.cancelStreamingCloudAudio()
    fun onCloudSegment(segment: ByteArray) = pipeline.onCloudSegment(segment)
    fun onTurnSegment(segment: ByteArray) = pipeline.onTurnSegment(segment)
    fun startRealtimeChat(doa: Int = MONO_INPUT_ZONE) = pipeline.startRealtimeChat(doa)
    fun appendRealtimeChatAudio(pcm: ByteArray) = pipeline.appendRealtimeChatAudio(pcm)
    fun finishRealtimeChat() = pipeline.finishRealtimeChat()

    internal fun onRealtimeSpeechStarted() = voiceBusiness.onRealtimeSpeechStarted()

    internal fun playRealtimeChatReply(token: RealtimePlaybackToken, reply: StreamingAudioReply) {
        voiceBusiness.onRealtimeReply(token.generation, token.responseId, reply)
    }

    fun onListeningStop() = pipeline.onListeningStop()
    internal fun onRecognized(turnId: String, text: String, final: Boolean, source: RecognitionSource) =
        pipeline.onRecognized(turnId, text, final, source)

    /** ASR evidence is sent to business-owned dialogue admission. */
    internal fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) =
        voiceBusiness.onAsrTurnEstablished(turnId, source)

    companion object {
        private const val TAG = "VoiceEngine"

        /** 弱网调试 hook 的云端人为延迟（晚于 cloudWaitMs 即本地赢）。 */
        private const val WEAK_NETWORK_DELAY_MS = 3_000L
    }
}
