package com.autovoice.app

import com.autovoice.voiceengine.request.StreamingCloudRunner
import com.autovoice.voiceengine.request.RealtimeChatRunner
import com.autovoice.voiceengine.request.RecognitionInput
import android.util.Log
import com.autovoice.common.telemetry.TelemetryClient
import com.autovoice.app.telemetry.TelemetryStages
import com.autovoice.business.OperationId
import com.autovoice.business.BusinessHandler
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voicebusiness.VoiceBusinessService
import com.autovoice.tts.PlaybackStage
import com.autovoice.tts.TtsPlaybackOutput
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.arbiter.SemanticArbitration
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import java.util.UUID
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voicebusiness.dialog.ConversationController
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.request.CandidateCoordinator
import com.autovoice.voiceengine.api.TextSubmission
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.request.ResultListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/**
 * Android 组合层连接采集回调、[CandidateCoordinator] 与 [VoiceBusinessService]。
 * 仲裁与识别控制由 Engine 实现提供，对话和输出策略归 DM。
 *
 * 生产装配走 [VoiceEngineFactory.create]；测试可直接注入 fake 链和出口。
 */
class VoiceEngine(
    cfg: DemoConfig,
    arbiter: SemanticArbitration,
    /**
     * 链路数据上报客户端（T6）：生产装配由 [VoiceEngineFactory.create] 注入（telemetry 未配置 → enabled=false
     * 的全 no-op 实例）；JVM 测试不传时用默认 disabled 实例，行为不变。
     */
    private val telemetry: TelemetryClient = TelemetryClient(
        source = "button",
        okHttp = OkHttpClient(),
        baseUrl = "",
        deviceId = null,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        enabled = false,
    ),
    private val networkAvailable: () -> Boolean,
    local: LocalChainRunner,
    cloud: CloudRunner,
    private val tts: TtsPlaybackOutput,
    /** 仲裁后的领域处理出口由业务服务持有；适配器不感知导航、车控实现。 */
    business: BusinessHandler,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val recognitionGate: RecognitionGate = RecognitionGate(),
    /** 本地 ASR 识别文本回调（Task 34：UI 显示识别结果，未检出时为 null）。 */
    onLocalRecognized: (String?) -> Unit = {},
    /** 模型回答文本（流式 partial 的最终兜底）。 */
    onReplyText: (String) -> Unit = {},
    private val debugBuild: Boolean = BuildConfig.DEBUG,
    /** 释放钩子（生产装配注册网关断开；Task 21 模式切换）。 */
    private val onClose: () -> Unit = {},
    /** 应用回到前台时预热云端连接；真正发送前仍会再次 ensureReady。 */
    private val onForeground: () -> Unit = {},
    dialogueIdleTimeoutMs: Long = 10_000,
    /** 新轮一经开始录音就通知云端桥，便于拦截旧轮迟到字幕/流。 */
    private val onTurnStarted: (String) -> Unit = {},
    /**
     * B5：云端 pending 占位回调（LLM 处理中，协议 §4.8）：收到 pending 帧 → true，
     * 最终语义到达 / 新一轮开始 → false。UI 据此显示"处理中…"徽标，无执行无播报。
     */
    onCloudPending: (Boolean) -> Unit = {},
    /** 云端语义通过端侧仲裁后释放其回复字幕；ASR 文本不受此门控。 */
    onCloudWon: (String) -> Unit = {},
    onTurnConfirmed: (String) -> Unit = {},
    /** 本地交互状态；只由 ConversationController 产生，ASR/NLU/仲裁器不直接修改 UI 状态。 */
    onDialogueState: (DialogueSnapshot) -> Unit = {},
    private val onTextInputError: (String) -> Unit = {},
    private val streamingCloud: StreamingCloudRunner? = null,
) {
    private val realtimeChat = cloud as? RealtimeChatRunner

    /** 弱网调试 hook（调试构建的 UI 开关）：true 且 [debugBuild] 时云端链人为延迟 [WEAK_NETWORK_DELAY_MS]。 */
    @Volatile
    var weakNetwork: Boolean = false

    internal val currentUtteranceId: String get() = input.currentUtteranceId

    /**
     * TTS 网络播放事件入口（T7）：TtsPlayer（MainViewModel 装配）的 onPlayEvent 接到这里，
     * 构造时（init）已绑定 telemetry.recordFor（T7 评审 C1，见下）——播放线程/主线程回调
     * 内部 @Synchronized 串行；enabled=false 时 recordFor no-op，零影响。
     */
    val onTtsPlayEvent: (stage: String, level: String, payload: Map<String, Any?>) -> Unit

    val candidates: CandidateCoordinator
    private val input: RecognitionInput

    private val voiceBusiness: VoiceBusinessService
    private val engineEvents: EngineEvents get() = voiceBusiness
    val conversation: ConversationController get() = voiceBusiness.conversation

    init {
        onTtsPlayEvent = tts::acceptPlaybackEvent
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
            resultListener = ResultListener { turnId, winner -> engineEvents.onTurnResult(turnId, winner) },
            recognitionGate = recognitionGate,
            onRecognitionStopped = { closeStoppedInputs(it) },
            onTurnConfirmed = { turnId ->
                streamingCloud?.commitStreamingTurn(turnId)
                onTurnConfirmed(turnId)
            },
            onReplyCaption = ::onReplyCaption,
            onReleaseReplyText = onCloudWon,
            cloudText = cloud as? CloudTextNluEngine,
            onLocalAdmissionPressure = { id -> telemetry.recordFor(id,"local_admission_pressure","warn",
                mapOf("reason" to "local_request_capacity")) },
            onTurnUnrecognized = if (cfg.frontend == "webrtc.apm") { turnId ->
                if (engineEvents.onTurnUnrecognized(turnId)) Log.i(TAG, "本轮未识别到可执行指令，结束处理")
            } else null,
            onTextFailure = { requestId, error ->
                Log.w(TAG, "text NLU request failed: $requestId", error)
                if (engineEvents.onTextFailure(requestId)) onTextInputError("云端处理失败，请重试")
            },
        )
        input = RecognitionInput(
            candidates, recognitionGate, streamingCloud, realtimeChat, scope, { engineEvents },
            onStarted = { id ->
                onTurnStarted(id)
                telemetry.begin(id)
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
        )
        voiceBusiness = VoiceBusinessService(
            tts = tts,
            business = business,
            scope = scope,
            dialogueIdleTimeoutMs = dialogueIdleTimeoutMs,
            engine = candidates,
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
            onReplyText = onReplyText,
            onCloudPending = onCloudPending,
            onDialogueState = onDialogueState,
            finishOpenRounds = telemetry::finishOpenRounds,
            endRound = telemetry::end,
            onDialogueIdleTimeout = { snapshot ->
                Log.i(TAG, "对话状态停留 ${dialogueIdleTimeoutMs}ms，退出对话（state=${snapshot.state}）")
            },
        )
    }

    /**
     * 释放引擎（Task 21 模式切换 / ViewModel 销毁）：断开网关连接（[onClose] 钩子）
     * + 取消引擎协程作用域（在途竞速、网关事件桥收集全部终止）。幂等；关闭后
     * [session] 不再产生状态回调/结果路由，装配时传入的 [scope] 不可复用
     * （生产装配每次重建引擎时新建专属 scope，不复用 viewModelScope）。
     */
    fun close() {
        input.close()
        telemetry.finishOpenRounds("engine_closed")
        runCatching { onClose() }.onFailure { Log.w(TAG, "引擎释放钩子失败", it) }
        voiceBusiness.close()
        telemetry.close()
        candidates.close()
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

    fun onForeground() = onForeground.invoke()

    fun onWake(keyword: String = "", doa: Int = MONO_INPUT_ZONE) {
        input.onWake()
        engineEvents.onWake(WakeEvent(keyword, doa, UUID.randomUUID().toString()))
    }

    fun onReplyCaption(turnId: String, text: String) = engineEvents.onReplyCaption(turnId, text)

    /** Explicit text bypasses audio capture and ASR but retains turn admission and arbitration. */
    fun submitText(text: String): TextSubmission = voiceBusiness.submitText(text) { requestId ->
        input.onTextAccepted(requestId)
        onTurnStarted(requestId)
        telemetry.begin(requestId)
        telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "explicit_text"))
        telemetry.record(TelemetryStages.VAD_START, "info", mapOf("source" to "explicit_text", "synthetic" to true))
        telemetry.record(TelemetryStages.VAD_END, "info", mapOf("source" to "explicit_text", "synthetic" to true))
    }

    /** Business controls new-input admission independently of capture and completed NLU work. */
    fun stopRecognition(doa: Int = 0) = candidates.stopRecognition(doa)

    private fun closeStoppedInputs(doa: Int) = input.closeStoppedInputs(doa)

    val recognitionEnabled: Boolean get() = candidates.recognitionEnabled

    fun dismissFollowUp(interactionId: String, originTurnId: String) =
        voiceBusiness.dismissFollowUp(interactionId, originTurnId)

    fun onFollowUpExpired(interactionId: String, expected: DialogueSnapshot? = null) =
        voiceBusiness.onFollowUpExpired(interactionId, expected)

    fun onInteractionExpired(interactionId: String) = voiceBusiness.onInteractionExpired(interactionId)

    fun resetDialogue() = voiceBusiness.resetDialogue()

    fun onListeningStart(interruptPlayback: Boolean = true, doa: Int = MONO_INPUT_ZONE) =
        input.onListeningStart(interruptPlayback, doa)

    fun setCloudPending(v: Boolean) = setCloudPending(currentUtteranceId, v)
    fun setCloudPending(turnId: String, v: Boolean) = engineEvents.setCloudPending(turnId, v)
    fun onVadStart() = input.onVadStart()
    fun onVadEnd() = input.onVadEnd()
    fun appendStreamingCloudAudio(pcm: ByteArray) = input.appendStreamingCloudAudio(pcm)
    fun finishStreamingCloudAudio() = input.finishStreamingCloudAudio()
    fun cancelStreamingCloudAudio() = input.cancelStreamingCloudAudio()
    fun onCloudSegment(segment: ByteArray) = input.onCloudSegment(segment)
    fun onTurnSegment(segment: ByteArray) = input.onTurnSegment(segment)
    fun startRealtimeChat(doa: Int = MONO_INPUT_ZONE) = input.startRealtimeChat(doa)
    fun appendRealtimeChatAudio(pcm: ByteArray) = input.appendRealtimeChatAudio(pcm)
    fun finishRealtimeChat() = input.finishRealtimeChat()

    internal fun onRealtimeSpeechStarted() = engineEvents.onRealtimeSpeechStarted()

    internal fun playRealtimeChatReply(token: RealtimePlaybackToken, reply: StreamingAudioReply) {
        engineEvents.onRealtimeReply(token.generation, token.responseId, reply)
    }

    fun onListeningStop() = input.onListeningStop()
    internal fun onRecognized(turnId: String, text: String, final: Boolean, source: RecognitionSource) =
        input.onRecognized(turnId, text, final, source)

    /** ASR evidence is sent to business-owned dialogue admission. */
    internal fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) =
        engineEvents.onAsrTurnEstablished(turnId, source)

    companion object {
        private const val TAG = "VoiceEngine"

        /** 弱网调试 hook 的云端人为延迟（晚于 cloudWaitMs 即本地赢）。 */
        private const val WEAK_NETWORK_DELAY_MS = 3_000L
    }
}
