package com.autovoice.voiceengine.android

import com.autovoice.common.api.*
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
    private val lease: RecognitionLease,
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
    private val observer = object : RecognitionLeaseListener {
        override fun onDiagnostic(event: CloudConnectionDiagnostic) {
            if (!closed.get()) onConnectionDiagnostic(event)
        }
        override fun onConnecting() {
            if (!closed.get()) onConnectionEvent(TelemetryStages.WS_CONNECT_START, "info", emptyMap())
        }
        override fun onReady(sessionId: String) {
            if (!closed.get()) onConnectionEvent(TelemetryStages.WS_READY, "info", mapOf("sessionId" to sessionId))
        }
        override fun onLost() {
            if (!closed.get()) onCloudUnavailable()
        }
        override fun onCaptionReset(turnId: String) {
            if (!closed.get()) this@GatewayRecognitionRuntime.onCaptionReset.invoke(turnId)
        }
        override fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) {
            if (!closed.get()) this@GatewayRecognitionRuntime.onRealtimeReply.invoke(generation, responseId, reply)
        }
        override fun onRequestFailure() {
            if (!closed.get()) onConnectionEvent(TelemetryStages.WS_RECONNECT_FAILED, "error",
                mapOf("reason" to "transport_failed", "turnRetried" to false))
        }
    }
    private val communication = lease.communication
    private val cloudAsr = CloudAsrEngine(communication,
        { text, final, id -> onAsrResult(text, final, id) }, { onAsrTurnEstablished(it) })
    private val cloudNlu = CloudNluEngine(communication, sink, pendingSignals,
        { onPendingReceived(it) }, { text, final, id -> onReplyText(id, text, final) })
    private val speechRoute = CloudSpeechRoute(asrModule, nluModule, recognitionGate, lease.upload,
        { text, final, id -> onAsrResult(text, final, id) }, { onAsrTurnEstablished(it) })

    init {
        asrModule.bindCloud(cloudAsr, cloudAsr::release, cloudAsr::close)
        nluModule.bindCloud(cloudNlu)
        nluModule.bindCloudText(cloudNlu)
        if (cfg.enabled) {
            cloudAsr.register()
            cloudNlu.register()
            lease.observe(observer)
        }
    }

    suspend fun ensureReady() = lease.ensureReady()

    fun warmUp() {
        if (!closed.get() && cfg.enabled && cfg.gatewayUrl.isNotBlank()) {
            scope.launch { runCatching { ensureReady() } }
        }
    }

    fun isCurrentRealtimeOutput(generation: Long) = lease.isCurrentRealtimeOutput(generation)

    override fun beginStreamingTurn(utteranceId: String, doa: Int) {
        if (cfg.enabled) speechRoute.beginStreamingTurn(utteranceId, doa)
    }

    override fun appendStreamingAudio(pcm: ByteArray) = speechRoute.appendStreamingAudio(pcm)
    override fun finishStreamingTurn(utteranceId: String, submitted: () -> Boolean) = speechRoute.finishStreamingTurn(utteranceId, submitted)
    override fun cancelStreamingTurn(utteranceId: String) = speechRoute.cancelStreamingTurn(utteranceId)
    override fun commitStreamingTurn(utteranceId: String) = speechRoute.commitStreamingTurn(utteranceId)
    override suspend fun understand(turnId: String, text: String): Reply = nluModule.understandCloudText(turnId, text)
    override suspend fun startRealtimeChat() = lease.startRealtimeChat()
    override suspend fun startRealtimeChat(onFailure: () -> Unit, onSpeech: () -> Unit) =
        lease.startRealtimeChat(onFailure) {
            onSpeech()
            onRealtimeSpeechStarted()
        }
    override fun appendRealtimeAudio(pcm: ByteArray) = lease.appendRealtimeAudio(pcm)
    override fun finishRealtimeChat() = lease.finishRealtimeChat()
    override suspend fun run(segment: ByteArray): Reply = run(segment, utteranceIdProvider())
    override suspend fun run(segment: ByteArray, utteranceId: String): Reply = speechRoute.run(segment, utteranceId)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lease.close()
        asrModule.closeCloud()
    }
}
