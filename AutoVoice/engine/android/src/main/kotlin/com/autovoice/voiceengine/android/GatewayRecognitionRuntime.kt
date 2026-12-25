package com.autovoice.voiceengine.android

import com.autovoice.common.*
import com.autovoice.common.telemetry.TelemetryStages
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voicecore.session.CloudRunner
import com.autovoice.voiceengine.AsrModule
import com.autovoice.voiceengine.CloudTextNluEngine
import com.autovoice.voiceengine.NluModule
import com.autovoice.voiceengine.RecognitionGate
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.cloud.CloudAsrEngine
import com.autovoice.voiceengine.cloud.CloudNluEngine
import com.autovoice.voiceengine.cloud.CloudSpeechRoute
import com.autovoice.voiceengine.request.RealtimeChatRunner
import com.autovoice.voiceengine.request.StreamingCloudRunner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch

/** Speech, text and realtime recognition on the application-owned gateway connection. */
internal class GatewayRecognitionRuntime(
    private val owner: GatewayConnectionOwner,
    private val cfg: CloudConfig,
    sink: DecisionSink,
    private val scope: CoroutineScope,
    pendingSignals: SendChannel<Unit> = Channel(Channel.BUFFERED),
    recognitionGate: RecognitionGate,
    private val asrModule: AsrModule,
    private val nluModule: NluModule,
) : CloudRunner, CloudTextNluEngine, RealtimeChatRunner, StreamingCloudRunner, AutoCloseable {
    @Volatile var onConnectionDiagnostic: (CloudConnectionDiagnostic) -> Unit = {}
    @Volatile var onConnectionEvent: (String, String, Map<String, Any?>) -> Unit = { _, _, _ -> }
    @Volatile var onReadySessionId: (String) -> Unit = {}
    @Volatile var onCloudUnavailable: () -> Unit = {}
    @Volatile var onPendingReceived: (String) -> Unit = {}
    @Volatile var onAsrResult: (String, Boolean, String) -> Unit = { _, _, _ -> }
    @Volatile var onAsrTurnEstablished: (String) -> Unit = {}
    @Volatile var onReplyText: (String, String, Boolean) -> Unit = { _, _, _ -> }
    @Volatile var onCaptionReset: (String) -> Unit = {}
    @Volatile var onRealtimeReply: (Long, String, StreamingAudioReply) -> Unit = { _, _, _ -> }
    @Volatile var onRealtimeSpeechStarted: () -> Unit = {}
    @Volatile var utteranceIdProvider: () -> String = { "" }

    private val closed = AtomicBoolean(false)
    private val diagnosticLock = Any()
    private var observedReady = 0L
    private val lease = owner.acquire()
    private val observer = object : GatewayConnectionOwner.Listener {
        override fun onDiagnostic(event: CloudConnectionDiagnostic) {
            synchronized(diagnosticLock) {
                onConnectionDiagnostic(event)
                if (event.outcome == CloudConnectionOutcome.READY) observedReady = event.attempt
            }
        }
        override fun onConnecting() = onConnectionEvent(TelemetryStages.WS_CONNECT_START, "info", emptyMap())
        override fun onReady(sessionId: String, recovery: SessionRecovery) {
            onReadySessionId(sessionId)
            onConnectionEvent(TelemetryStages.WS_READY, "info", mapOf("sessionId" to sessionId))
        }
        override fun onLost() {
            realtimeChatChannel.onTransportLost()
            onCloudUnavailable()
        }
        override fun onChatReply(reply: StreamingAudioReply) = realtimeChatChannel.onReply(reply)
        override fun onChatSpeechStarted() = realtimeChatChannel.onSpeechStarted()
        override fun onChatFailure() = realtimeChatChannel.onStreamFailed()
    }
    private val realtimeChatChannel: GatewayRealtimeChatChannel by lazy {
        GatewayRealtimeChatChannel(lease.client, lease.bridge, lease.protocol, scope, ::ensureReady,
            { lease.sessionId }, { generation, responseId, reply -> onRealtimeReply(generation, responseId, reply) })
    }
    private val businessSpeech = GatewayBusinessSpeechChannel(
        lease.client, lease.bridge, lease.protocol, scope, ::ensureReady, { lease.sessionId },
        owner.locationProvider, ::onSpeechTransportFailure,
        { turnId -> onCaptionReset(turnId) },
    )
    private val textChannel = GatewayBusinessTextChannel(
        lease.client, lease.bridge, lease.protocol, ::ensureReady, { lease.sessionId },
    ) { error -> onSpeechTransportFailure(error, false) }
    private val communication = GatewaySpeechCommunication(lease.bridge,
        { id, text -> textChannel.run(id, text) }, businessSpeech::run)
    private val cloudAsr = CloudAsrEngine(communication,
        { text, final, id -> onAsrResult(text, final, id) }, { onAsrTurnEstablished(it) })
    private val cloudNlu = CloudNluEngine(communication, sink, pendingSignals,
        { onPendingReceived(it) }, { text, final, id -> onReplyText(id, text, final) })
    private val registrations = if (cfg.enabled) listOf(cloudAsr.register(), cloudNlu.register()) else emptyList()
    private val speechRoute = CloudSpeechRoute(asrModule, nluModule, recognitionGate, businessSpeech,
        { text, final, id -> onAsrResult(text, final, id) }, { onAsrTurnEstablished(it) })

    init {
        asrModule.bindCloud(cloudAsr, cloudAsr::release, cloudAsr::close)
        nluModule.bindCloud(cloudNlu)
        nluModule.bindCloudText(cloudNlu)
        if (cfg.enabled) lease.observe(observer)
    }

    suspend fun ensureReady() {
        lease.ensureReady()
        // Another lease may have completed the handshake before this runtime was assembled.
        synchronized(diagnosticLock) {
            val attempt = lease.readyAttempt ?: return
            if (attempt > observedReady && cfg.enabled) {
                observedReady = attempt
                runCatching {
                    onConnectionDiagnostic(CloudConnectionDiagnostic(attempt, CloudConnectionOutcome.STARTED))
                    onConnectionDiagnostic(CloudConnectionDiagnostic(attempt, CloudConnectionOutcome.READY))
                }
                onReadySessionId(lease.sessionId)
            }
        }
    }

    fun warmUp() {
        if (!closed.get() && cfg.enabled && cfg.gatewayUrl.isNotBlank()) {
            scope.launch { runCatching { ensureReady() } }
        }
    }

    fun clockOffsetMs() = owner.clockOffsetMs()
    fun isCurrentRealtimeOutput(generation: Long) = realtimeChatChannel.isCurrentOutput(generation)

    private fun onSpeechTransportFailure(error: Throwable, streaming: Boolean) {
        lease.transportFailed(error)
        if (!streaming) onConnectionEvent(TelemetryStages.WS_RECONNECT_FAILED, "error",
            mapOf("reason" to "transport_failed", "turnRetried" to false))
    }

    override fun beginStreamingTurn(utteranceId: String, doa: Int) {
        if (cfg.enabled) speechRoute.beginStreamingTurn(utteranceId, doa)
    }

    override fun appendStreamingAudio(pcm: ByteArray) = speechRoute.appendStreamingAudio(pcm)
    override fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean) = speechRoute.finishStreamingTurn(utteranceId, submitted)
    override fun cancelStreamingTurn(utteranceId: String) = speechRoute.cancelStreamingTurn(utteranceId)
    override fun commitStreamingTurn(utteranceId: String) = speechRoute.commitStreamingTurn(utteranceId)
    override suspend fun understand(turnId: String, text: String): Reply = nluModule.understandCloudText(turnId, text)
    override suspend fun startRealtimeChat() = realtimeChatChannel.startRealtimeChat()
    override suspend fun startRealtimeChat(onFailure: () -> Unit, onSpeech: () -> Unit) =
        realtimeChatChannel.startRealtimeChat(onFailure) {
            onSpeech()
            onRealtimeSpeechStarted()
        }
    override fun appendRealtimeAudio(pcm: ByteArray) = realtimeChatChannel.appendRealtimeAudio(pcm)
    override fun finishRealtimeChat() = realtimeChatChannel.finishRealtimeChat()
    override suspend fun run(segment: ByteArray): Reply = run(segment, utteranceIdProvider())
    override suspend fun run(segment: ByteArray, utteranceId: String): Reply = speechRoute.run(segment, utteranceId)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lease.close()
        registrations.forEach { it.unregister() }
        asrModule.closeCloud()
        businessSpeech.close()
        finishRealtimeChat()
    }
}
