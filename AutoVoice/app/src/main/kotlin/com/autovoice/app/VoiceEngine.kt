package com.autovoice.app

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
import com.autovoice.voiceengine.api.Capture
import com.autovoice.voiceengine.api.CaptureEvent
import com.autovoice.voiceengine.api.AsrEvent
import com.autovoice.voiceengine.api.WakeEvent
import com.autovoice.voiceengine.api.MONO_INPUT_ZONE
import java.util.UUID
import com.autovoice.voiceengine.api.EngineEvents
import com.autovoice.voicecore.AsrResult
import com.autovoice.voiceengine.api.RecognitionSource
import com.autovoice.voicebusiness.dialog.ConversationController
import com.autovoice.voicebusiness.dialog.DialogueSnapshot
import com.autovoice.voiceengine.request.CandidateCoordinator
import com.autovoice.voiceengine.api.TextSubmission
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voicecore.session.LocalChainRunner
import com.autovoice.voiceengine.request.ResultListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

    /**
     * 当前话语的链路追踪 ID（T6）：由录音开始（[onListeningStart]）建立 captureId，
     * VAD/ASR/NLU 与网关共用该 id，单一 id 贯穿本轮全部插桩
     * （audio_start/tts_request 上行 + telemetry 事件）；云端链在 IO 线程读取，
     * volatile 可见。无 VAD 场景（vadUnavailable）由 [onTurnSegment] 兜底产生。
     */
    @Volatile internal var currentUtteranceId: String = ""
        private set

    /**
     * TTS 网络播放事件入口（T7）：TtsPlayer（MainViewModel 装配）的 onPlayEvent 接到这里，
     * 构造时（init）已绑定 telemetry.recordFor（T7 评审 C1，见下）——播放线程/主线程回调
     * 内部 @Synchronized 串行；enabled=false 时 recordFor no-op，零影响。
     */
    val onTtsPlayEvent: (stage: String, level: String, payload: Map<String, Any?>) -> Unit

    /** 本轮云端 VAD 段计数（T7 vad 聚合统计；onListeningStart 清零，onCloudSegment 累加）。 */
    private var turnSegmentCount = 0

    /** 本轮云端 VAD 段总时长 ms（T7 vad 聚合统计；16k 单声道 16bit，bytes/32 = ms）。 */
    private var turnSegmentsTotalMs = 0L

    /** 新轮 SpeechStart 到达前忽略上一轮迟到的 SpeechEnd。 */
    @Volatile
    private var awaitingVadStart = true

    /** 只管理采集资源事实与候选生产，不拥有对话状态。 */
    val candidates: CandidateCoordinator

    /** Input permit is invalidated by stopRecognition; completed NLU output is intentionally not gated here. */
    @Volatile private var activeCapture: Capture? = null
    @Volatile private var capturePermit: RecognitionGate.InputPermit? = null
    @Volatile private var streamingTurnId: String = ""
    /** Realtime feed has its own admission epoch; reopening recognition cannot revive an old chat. */
    private val realtimeInputLock = Any()
    private var realtimeRecordId = ""
    private var realtimePermit: RecognitionGate.InputPermit? = null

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
            onRecognitionStopped = ::closeStoppedInputs,
            onTurnConfirmed = { turnId ->
                streamingCloud?.commitStreamingTurn(turnId)
                onTurnConfirmed(turnId)
            },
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
        synchronized(realtimeInputLock) {
            recognitionGate.stopRecognition()
            realtimePermit = null
            realtimeChat?.finishRealtimeChat()
        }
        capturePermit = null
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
        currentUtteranceId = ""
        engineEvents.onWake(WakeEvent(keyword, doa, UUID.randomUUID().toString()))
    }

    fun onReplyCaption(turnId: String, text: String) = engineEvents.onReplyCaption(turnId, text)

    /** Explicit text bypasses audio capture and ASR but retains turn admission and arbitration. */
    fun submitText(text: String): TextSubmission = voiceBusiness.submitText(text) { requestId ->
        currentUtteranceId = requestId
        onTurnStarted(requestId)
        telemetry.begin(requestId)
        telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "explicit_text"))
        telemetry.record(TelemetryStages.VAD_START, "info", mapOf("source" to "explicit_text", "synthetic" to true))
        telemetry.record(TelemetryStages.VAD_END, "info", mapOf("source" to "explicit_text", "synthetic" to true))
    }

    /** Business controls new-input admission independently of capture and completed NLU work. */
    fun stopRecognition(doa: Int = 0) = candidates.stopRecognition(doa)

    private fun closeStoppedInputs(doa: Int) {
        synchronized(realtimeInputLock) {
            if (realtimePermit != null && !recognitionGate.accepts(realtimePermit)) {
                realtimeChat?.finishRealtimeChat()
                realtimePermit = null
            }
        }
        if (doa == 0 || capturePermit?.doa == doa) {
            capturePermit = null
            streamingCloud?.stopUnfinalizedStreamingTurn(streamingTurnId)
        }
    }

    val recognitionEnabled: Boolean get() = candidates.recognitionEnabled

    fun dismissFollowUp(interactionId: String, originTurnId: String) =
        voiceBusiness.dismissFollowUp(interactionId, originTurnId)

    fun onFollowUpExpired(interactionId: String, expected: DialogueSnapshot? = null) =
        voiceBusiness.onFollowUpExpired(interactionId, expected)

    fun onInteractionExpired(interactionId: String) = voiceBusiness.onInteractionExpired(interactionId)

    fun resetDialogue() = voiceBusiness.resetDialogue()

    // ------------------------------------------------------------------ 话语入口（MainViewModel 接线）

    /**
     * 录音开始：建立新的 captureId，但不抢占状态机的当前 turn；网络可用则重新启用云端路由（断网恢复
     * 场景），否则立即挂起云端（本轮起只跑本地链，reason `cloud_unreachable`），
     * 再进入 LISTENING。
     */
    fun onListeningStart(interruptPlayback: Boolean = true, doa: Int = MONO_INPUT_ZONE) {
        // 先建立 captureId 用于链路关联；只有 ASR/有效语义证据才能把它晋升为当前 turn。
        val capture = Capture(UUID.randomUUID().toString(), doa)
        val captureId = capture.recordId
        activeCapture = capture
        currentUtteranceId = captureId
        engineEvents.onCapture(CaptureEvent.Started(capture, interruptPlayback))
        // captureId 先用于链路关联；尚未得到语音证据时不替换状态机当前 turnId。
        onTurnStarted(captureId)
        telemetry.begin(captureId)
        telemetry.record(TelemetryStages.UTTERANCE_START, "info", mapOf("source" to "recording_start"))
        val originalPermit = recognitionGate.admitInput(doa)
        capturePermit = originalPermit
        streamingTurnId = ""
        // T7 vad 聚合统计：本轮从零开始
        turnSegmentCount = 0
        turnSegmentsTotalMs = 0L
        awaitingVadStart = true
        // activeNetwork 只能作诊断提示，不能作为硬门禁：网络切换期间它可能短暂为 null，
        // WebSocket 的真实 connect/send 结果才是云端是否可用的权威信号。
        if (!networkAvailable()) Log.w(TAG, "activeNetwork unavailable; probing gateway directly")
        candidates.onCloudAvailable()
        candidates.beginCapture(captureId, doa) { recognitionGate.accepts(originalPermit) }
    }

    /**
     * B5：云端 pending 占位状态（true = LLM 处理中，仅 UI 状态；false = 已清除）。
     * 由 [GatewayCloudRunner.onPendingReceived]（收到 pending 帧）与
     * [onTurnResult]（最终语义到达）调用。
     */
    fun setCloudPending(v: Boolean) = setCloudPending(currentUtteranceId, v)

    fun setCloudPending(turnId: String, v: Boolean) = engineEvents.setCloudPending(turnId, v)

    /**
     * VAD 语音段开始（录音实时，SpeechStart 触发，需求 2）：
     *  - 打开由录音开始预先建立的 capture，但不改变对话状态；
     *  - 会话与云端链共用该 id；
     *  - 同轮后续段：不重复产生，只记 vad_start。
     * 守卫：非录音中（LISTENING）的杂散 SpeechStart 忽略。
     */
    fun onVadStart() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (!candidates.isCapturing(currentUtteranceId)) return
        awaitingVadStart = false
        val capture = activeCapture ?: return
        engineEvents.onCapture(CaptureEvent.Opened(capture))
        telemetry.record(TelemetryStages.VAD_START, "info", emptyMap())
        streamingTurnId = currentUtteranceId
        capturePermit?.let { streamingCloud?.beginStreamingTurn(currentUtteranceId, it.doa) }
    }

    /**
     * VAD 语音段结束（录音实时，SpeechEnd 触发，需求 2）：记 vad_end 事件（与
     * [onVadStart] 配对；无话语时静默跳过——防杂散事件）。
     */
    fun onVadEnd() {
        if (!recognitionGate.accepts(capturePermit)) return
        if (currentUtteranceId.isBlank() || awaitingVadStart) return
        telemetry.record(TelemetryStages.VAD_END, "info", emptyMap())
    }

    fun appendStreamingCloudAudio(pcm: ByteArray) {
        if (pcm.isNotEmpty() && recognitionGate.accepts(capturePermit)) streamingCloud?.appendStreamingAudio(pcm)
    }

    /** 按钮抬手时 VAD 可能尚未产生 SpeechEnd，显式收口，幂等。 */
    fun finishStreamingCloudAudio() {
        if (recognitionGate.accepts(capturePermit)) streamingCloud?.finishStreamingTurn(currentUtteranceId)
        else streamingCloud?.cancelStreamingTurn(currentUtteranceId)
    }

    /** VAD 误报/过短录音不形成业务轮时，撤销已经预先打开的实时上行。 */
    fun cancelStreamingCloudAudio() {
        streamingCloud?.cancelStreamingTurn(streamingTurnId)
        streamingTurnId = ""
    }

    /**
     * 云端路段（Task 49 双路：VAD 切出的语音段，按住期间每切出一段喂一段，
     * 0..n 个）：入队串行上云，回复挂在会话的云端收敛点。
     * 必须在 [onTurnSegment] 之前全部喂完（会话防御丢弃倒序段）。
     * T7：累加本轮 VAD 聚合统计（段数/总时长，随 onTurnSegment 的 vad 事件上报）。
     */
    fun onCloudSegment(segment: ByteArray) {
        if (!recognitionGate.accepts(capturePermit)) return
        if (candidates.appendCloudSegment(currentUtteranceId, segment)) {
            turnSegmentCount += 1
            turnSegmentsTotalMs += durationMs(segment.size)
        }
    }

    /**
     * 本地路整段音频（Task 49 双路：抬手后完整降噪段）：无录音开始事件的直接输入场景
     * 兜底产生 captureId 并开启 telemetry 轮（首个 SpeechStart 缺席，
     * 否则本轮事件全丢）；再记录 VAD 事件（含本轮聚合统计：段数/总时长；maxProb 在
     * VadSegmenter 内、AudioRecorder 持有，此处不可得）+ 上传 VAD 后 PCM 到数据平台
     * （T6），最后启动双路竞速收敛。
    */
    fun onTurnSegment(segment: ByteArray) {
        if (!recognitionGate.accepts(capturePermit)) {
            candidates.cancelCapture(currentUtteranceId)
            return
        }
        val capture = activeCapture ?: return
        val captureId = capture.recordId
        engineEvents.onCapture(CaptureEvent.Opened(capture))
        telemetry.record(
            TelemetryStages.VAD,
            "info",
            mapOf(
                "bytes" to segment.size,
                "durationMs" to durationMs(segment.size),
                // 聚合：云端段数 + 本地整段 = 本轮 VAD 切段总数；总时长为云端段 + 本地段之和
                "segmentCount" to turnSegmentCount + 1,
                "totalMs" to turnSegmentsTotalMs + durationMs(segment.size),
            ),
        )
        telemetry.uploadAudio(captureId, segment)
        candidates.submitTurn(captureId, segment) { engineEvents.onCapture(CaptureEvent.Finalized(capture)) }
    }

    /** 进入闲聊域后建立 Realtime 会话；麦克风数据由 [appendRealtimeChatAudio] 连续上送。 */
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
                .onFailure { Log.w("VoiceEngine", "start realtime chat failed", it) }
        }
    }

    fun appendRealtimeChatAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(realtimeInputLock) {
            if (realtimePermit == null || !recognitionGate.accepts(realtimePermit)) return
            runCatching { realtimeChat?.appendRealtimeAudio(pcm) }
                .onFailure { Log.w("VoiceEngine", "append realtime audio failed", it) }
        }
    }

    fun finishRealtimeChat() {
        synchronized(realtimeInputLock) {
            realtimePermit = null
            realtimeChat?.finishRealtimeChat()
        }
    }

    internal fun onRealtimeSpeechStarted() = engineEvents.onRealtimeSpeechStarted()

    internal fun playRealtimeChatReply(token: RealtimePlaybackToken, reply: StreamingAudioReply) {
        engineEvents.onRealtimeReply(token.generation, token.responseId, reply)
    }

    /** 16k 单声道 16bit PCM 字节数 → 毫秒（与 AudioRecorder/TtsPlayer 同口径：32000B/s）。 */
    private fun durationMs(bytes: Int): Long = bytes * 1000L / 32_000

    /** 录音中止（用户抬手/放弃）：回 IDLE；进行中的竞速不受影响（会话防御）。 */
    fun onListeningStop() {
        val id = currentUtteranceId
        capturePermit = null
        activeCapture?.let { engineEvents.onCapture(CaptureEvent.Cancelled(it)) }
        if (candidates.cancelCapture(id)) telemetry.end(id, "capture_rejected")
    }

    /** ASR recognition updates are independent of semantic arbitration. */
    internal fun onRecognized(turnId: String, text: String, final: Boolean, source: RecognitionSource): Boolean {
        if (turnId.isEmpty()) {
            // The realtime channel owns its continuous transcript, outside ordinary capture turns.
            return synchronized(realtimeInputLock) {
                if (!recognitionGate.accepts(realtimePermit)) return@synchronized false
                val doa = realtimePermit?.doa ?: return@synchronized false
                engineEvents.onRecognized(AsrEvent(realtimeRecordId, doa, source, text, final, realtime = true))
                true
            }
        }
        return candidates.onTranscript(turnId, source, AsrResult(text, final), engineEvents::onRecognized)
    }

    /** ASR evidence is sent to business-owned dialogue admission. */
    internal fun onAsrTurnEstablished(turnId: String, source: RecognitionSource) =
        engineEvents.onAsrTurnEstablished(turnId, source)

    companion object {
        private const val TAG = "VoiceEngine"

        /** 弱网调试 hook 的云端人为延迟（晚于 cloudWaitMs 即本地赢）。 */
        private const val WEAK_NETWORK_DELAY_MS = 3_000L
    }
}
