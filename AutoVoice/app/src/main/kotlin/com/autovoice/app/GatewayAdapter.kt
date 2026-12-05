package com.autovoice.app

import com.autovoice.common.GatewaySession
import com.autovoice.common.CloudConnectionDiagnostic
import com.autovoice.voiceengine.request.StreamingCloudRunner
import com.autovoice.voiceengine.request.RealtimeChatRunner
import com.autovoice.common.GatewayRealtimeChatChannel
import com.autovoice.common.GatewayBusinessTextChannel
import com.autovoice.common.GatewayBusinessSpeechChannel
import com.autovoice.business.TravelGuideSession
import com.autovoice.business.TravelGuideSnapshot

import android.util.Log
import com.autovoice.app.telemetry.TelemetryStages
import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.common.GatewaySpeechCommunication
import com.autovoice.gatewayclient.GatewayClientFactory
import com.autovoice.gatewayclient.GatewayConnectionPolicy
import com.autovoice.messaging.MessageListener
import com.autovoice.tts.RealtimePlaybackToken
import com.autovoice.voicebusiness.navigation.NavigationTaskContextRef
import com.autovoice.tts.GatewayTtsSynthesizer
import com.autovoice.tts.TtsSynthesizer
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voiceengine.AsrModule
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.NluModule
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.arbiter.DecisionSink
import com.autovoice.voiceengine.cloud.CloudSpeechRoute
import com.autovoice.voiceengine.cloud.CloudAsrEngine
import com.autovoice.voiceengine.cloud.CloudNluEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch

/**
 * VoiceEngine's cloud speech route backed by a shared gateway transport. It owns the cloud
 * ASR/NLU modules; GatewayBridge only dispatches typed frames and correlates request slots.
 * Ordinary PCM upload, realtime chat, navigation context and TTS have independent owners.
 *
 * 故障语义（Task 15 M1 裁定）：ready 前失败（连接/重试耗尽）→ 抛 [CloudUnavailableException]
 * 且不 latch；ready 后失败（发送中断/收包错误）→ 先调 [onCloudUnavailable] latch
 * 后续话语只跑本地，再抛 [CloudUnavailableException]。两种故障本轮都回落到本地链。
 */
internal class GatewayCloudRunner(
    private val cfg: CloudConfig,
    private val sink: DecisionSink,
    private val scope: CoroutineScope,
    /** B5：云端 pending 占位信号（LLM 处理中）→ 透传给桥，桥对账后发出。 */
    private val pendingSignals: SendChannel<Unit> = Channel(Channel.BUFFERED),
    private val locationProvider: () -> Pair<Double, Double>? = { null },
    private val navigationContextProvider: () -> NavigationTaskContextRef? = { null },
    private val recognitionGate: RecognitionGate,
    private val asrModule: AsrModule,
    private val nluModule: NluModule,
    onGuideChanged: (TravelGuideSnapshot) -> Unit = {},
) : CloudRunner, CloudTextNluEngine, RealtimeChatRunner, StreamingCloudRunner {
    private val closed = AtomicBoolean(false)
    @Volatile var onConnectionDiagnostic: (CloudConnectionDiagnostic) -> Unit = {}

    private val client = GatewayClientFactory.create(
        url = cfg.gatewayUrl,
        // M5 鉴权：hello 注入设备凭据（auth-enabled 网关必填；未配置则保持老 hello）
        deviceId = cfg.deviceId,
        authToken = cfg.authToken,
        policy = GatewayConnectionPolicy(
            connectTimeoutMs = 3_000,
            reconnectAttempts = 0, // 断线结束当前轮，不重放音频
        ),
    )
    private val protocol = GatewayProtocolSender(client)
    private val bridge: GatewayBridge = GatewayBridge(
        client,
        scope,
        { reply -> realtimeChatChannel.onReply(reply) },
        { onRealtimeSpeechStarted() },
        { realtimeChatChannel.onStreamFailed() },
    )
    private val communication = GatewaySpeechCommunication(bridge, { id, text -> textChannel.run(id, text) }) { segment, turnId ->
        businessSpeech.run(segment, turnId)
    }
    private val cloudAsr = CloudAsrEngine(
        communication,
        { text, final, turnId -> onAsrResult(text, final, turnId) },
        { turnId -> onAsrTurnEstablished(turnId) },
    )
    private val cloudNlu = CloudNluEngine(
        communication,
        sink,
        pendingSignals,
        { turnId -> onPendingReceived(turnId) },
        { text, final, turnId -> onReplyText(turnId, text, final) },
    )
    private val speechRegistrations = listOf(cloudAsr.register(), cloudNlu.register())
    val travelGuide = TravelGuideSession(
        startStream = protocol::travelStart,
        cancelStream = { protocol.cancelTurn(it, "new_admitted_turn") },
        publish = onGuideChanged,
    )
    private val travelRegistration = bridge.register(setOf("document_stream"), object : MessageListener {
        override fun onMessage(message: GatewayMessage) {
            val payload = message.payload
            val turnId = payload.get("utteranceId")?.takeIf { it.isJsonPrimitive }?.asString ?: return
            val segmentId = payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString ?: return
            if (payload.get("format")?.asString != "text/markdown") return
            val operation = payload.get("operation")?.asString ?: return
            val text = payload.get("text")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            travelGuide.frame(turnId, segmentId, operation, text)
        }
    })
    init {
        asrModule.bindCloud(cloudAsr, cloudAsr::release, cloudAsr::close)
        nluModule.bindCloud(cloudNlu)
        nluModule.bindCloudText(cloudNlu)
    }
    private val realtimeChatChannel: GatewayRealtimeChatChannel by lazy {
        GatewayRealtimeChatChannel(client, bridge, protocol, scope, ::ensureReady, { sessionId }) {
                generation, responseId, reply -> onRealtimeReply(RealtimePlaybackToken(generation, responseId), reply)
        }
    }
    val ttsSynthesizer: TtsSynthesizer = GatewayTtsSynthesizer(bridge, protocol, ::ensureReady)
    private val navigationChannel = GatewayNavigationContextChannel(
        bridge, protocol, client, ::isGatewayReady, { sessionId }, { onNavigationContextMissing(it) },
    )
    private val businessSpeech = GatewayBusinessSpeechChannel(
        client, bridge, protocol, scope, ::ensureReady, { sessionId },
        locationProvider, { navigationContextProvider()?.toGatewayContext() }, ::onSpeechTransportFailure,
        { turnId -> onCaptionReset(turnId) },
    )
    private val speechRoute = CloudSpeechRoute(
        asrModule, nluModule, recognitionGate, businessSpeech,
        { text, final, turn -> onAsrResult(text, final, turn) }, { onAsrTurnEstablished(it) },
    )
    private val textChannel: GatewayBusinessTextChannel by lazy {
        GatewayBusinessTextChannel(client, bridge, protocol, ::ensureReady, { sessionId }) { error ->
            onSpeechTransportFailure(error, false)
        }
    }

    /** D05b:采用确认上行;ready 前忽略。 */
    fun sendNavigationSelectionStart(context: NavigationTaskContextRef) = navigationChannel.publish(context)

    /** 由 [VoiceEngineFactory.create] 在 engine 装配完成后绑定到候选协调器。 */
    var onCloudUnavailable: () -> Unit = {}
    var onNavigationContextMissing: (NavigationTaskContextRef) -> Unit = {}

    private val gatewaySession: GatewaySession = GatewaySession(
        client, scope,
        onDiagnostic = { onConnectionDiagnostic(it) },
        onConnecting = { onConnectionEvent(TelemetryStages.WS_CONNECT_START, "info", emptyMap()) },
        onReady = { id, recovery ->
            onSessionRecovery(recovery.state, recovery.navigationCandidatesValid)
            onReadySessionId(id)
            onConnectionEvent(TelemetryStages.WS_READY, "info", mapOf("sessionId" to id))
        },
        onLost = {
            travelGuide.transportLost()
            realtimeChatChannel.onTransportLost()
            onCloudUnavailable()
        },
    )
    private val sessionId: String get() = gatewaySession.sessionId

    /**
     * B5：收到云端 pending 帧的回调（由 [VoiceEngineFactory.create] 装配后绑定 →
     * engine.setCloudPending(true)，UI 显示"处理中…"）。清除由 onTurnResult /
     * onListeningStart 收口。
     */
    @Volatile
    var onPendingReceived: (String) -> Unit = {}

    /** 独立 ASR/PGS 输出，不等待语义仲裁。 */
    @Volatile
    var onAsrResult: (String, Boolean, String) -> Unit = { _, _, _ -> }

    /** ASR/AEC 确认新话语；与识别文本事件独立。 */
    @Volatile
    var onAsrTurnEstablished: (String) -> Unit = {}

    /** 模型回答文本累计快照，用于音频播放期间上屏。 */
    @Volatile
    var onReplyText: (String, String, Boolean) -> Unit = { _, _, _ -> }
    var onCaptionReset: (String) -> Unit = {}

    fun startTravelGuide(turnId: String) = travelGuide.admit(turnId, bridge.segmentForTurn(turnId))

    @Volatile
    var onRealtimeReply: (RealtimePlaybackToken, StreamingAudioReply) -> Unit = { _, _ -> }

    fun isCurrentRealtimeOutput(token: RealtimePlaybackToken): Boolean =
        realtimeChatChannel.isCurrentOutput(token.generation)

    @Volatile
    var onRealtimeSpeechStarted: () -> Unit = {}

    /**
     * 当前话语 utteranceId 读取器（T6）：由 [VoiceEngineFactory.create] 在 engine 装配完成后
     * 绑定到 `engine.currentUtteranceId`；空串时发帧不携带 utteranceId（服务端视为未提供）。
     */
    @Volatile var utteranceIdProvider: () -> String = { "" }

    /**
     * ready 回执的 sessionId 回调（T6 评审 C1）：由 [VoiceEngineFactory.create] 绑定到
     * `telemetry::onSessionId`——round body 按会话关联，缺此转发服务端
     * recordDeviceRound 会把 session_id="" 落库，轮次无法按会话查询。
     */
    @Volatile
    var onReadySessionId: (String) -> Unit = {}

    /** Server-reported recovery state and candidate validity from the ready frame. */
    var onSessionRecovery: (state: String, candidatesValid: Boolean) -> Unit = { _, _ -> }

    @Volatile
    var onConnectionEvent: (String, String, Map<String, Any?>) -> Unit = { _, _, _ -> }

    /** 时钟同步：委托网关客户端的时钟偏移（ready.serverTime 握手估算，每次握手刷新）。 */
    fun clockOffsetMs(): Long = client.clockOffsetMs()

    /** 释放：断开网关连接（幂等）；引擎 close() 时调用（Task 21 模式切换）。 */
    fun close() {
        if (!closed.compareAndSet(false,true)) return
        travelGuide.close()
        speechRegistrations.forEach { it.unregister() }
        travelRegistration.unregister()
        asrModule.closeCloud()
        navigationChannel.close()
        businessSpeech.close()
        finishRealtimeChat()
        gatewaySession.close()
    }

    /** 前台预热不影响当前会话；失败留给真正话语的 ensureReady 重试并降级。 */
    fun warmUp() {
        if (!cfg.enabled || cfg.gatewayUrl.isBlank()) return
        scope.launch {
            runCatching { ensureReady() }
                .onFailure { Log.w("GatewayCloudRunner", "foreground warm-up failed; retry is available") }
        }
    }

    private fun isGatewayReady() = gatewaySession.ready

    private suspend fun ensureReady() = gatewaySession.ensureReady()

    override fun beginStreamingTurn(utteranceId: String, doa: Int) {
        if (cfg.enabled) speechRoute.beginStreamingTurn(utteranceId, doa)
    }

    override fun appendStreamingAudio(pcm: ByteArray) = speechRoute.appendStreamingAudio(pcm)
    override fun finishStreamingTurn(utteranceId: String) = speechRoute.finishStreamingTurn(utteranceId)
    override fun cancelStreamingTurn(utteranceId: String) = speechRoute.cancelStreamingTurn(utteranceId)
    override fun stopUnfinalizedStreamingTurn(utteranceId: String) = speechRoute.stopUnfinalizedStreamingTurn(utteranceId)
    override suspend fun understand(turnId: String, text: String): Reply {
        travelGuide.confirmTurn(turnId)
        return nluModule.understandCloudText(turnId, text)
    }
    override fun commitStreamingTurn(utteranceId: String) = speechRoute.commitStreamingTurn(utteranceId)

    private fun onSpeechTransportFailure(error: Throwable, streaming: Boolean) {
        gatewaySession.transportFailed(error)
        if (!streaming) {
            val details = mutableMapOf<String, Any?>(
                "reason" to "transport_failed", "turnRetried" to false,
            )
            onConnectionEvent(TelemetryStages.WS_RECONNECT_FAILED, "error", details)
        }
    }

    override suspend fun startRealtimeChat() = realtimeChatChannel.startRealtimeChat()

    override fun appendRealtimeAudio(pcm: ByteArray) = realtimeChatChannel.appendRealtimeAudio(pcm)

    override fun finishRealtimeChat() = realtimeChatChannel.finishRealtimeChat()

    override suspend fun run(segment: ByteArray): Reply = run(segment, utteranceIdProvider())

    override suspend fun run(segment: ByteArray, utteranceId: String): Reply = speechRoute.run(segment, utteranceId)
}
