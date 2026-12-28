package com.autovoice.common

import com.autovoice.common.api.*
import com.autovoice.voicecore.StreamingAudioReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** All transport handles, including partially installed subscriptions, belong to this lease. */
internal class GatewayRecognitionLease(
    private val lease: GatewayConnectionOwner.Lease,
    parent: CoroutineScope,
    location: () -> SpeechPosition?,
    private val onSessionId: (String) -> Unit,
) : RecognitionLease {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    @Volatile private var listener: RecognitionLeaseListener? = null
    private val current get() = listener?.takeIf { lease.active.get() }
    private val diagnosticLock = Any()
    private var observedReady = 0L

    private val chat = GatewayRealtimeChatChannel(lease.client, lease.bridge, lease.protocol, scope,
        ::ensureReady, { lease.sessionId }) { generation, id, reply ->
        current?.onRealtimeReply(generation, id, reply)
    }
    private val speech = GatewayBusinessSpeechChannel(lease.client, lease.bridge, lease.protocol, scope,
        ::ensureReady, { lease.sessionId }, location, ::failed, { current?.onCaptionReset(it) }, lease)
    private val text = GatewayBusinessTextChannel(lease.client, lease.bridge, lease.protocol,
        ::ensureReady, { lease.sessionId }, { failed(it, false) }, lease)

    init {
        lease.own(AutoCloseable { scope.cancel() })
        lease.own(AutoCloseable { speech.close() })
        lease.own(AutoCloseable { chat.finishRealtimeChat() })
    }

    private fun failed(error: Throwable, streaming: Boolean) {
        lease.transportFailed(error)
        if (!streaming) current?.onRequestFailure()
    }

    override val upload: SpeechUpload = object : SpeechUpload by speech {
        override fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean) {
            lease.admit()
            speech.beginStreamingTurn(utteranceId) { lease.active.get() && inputAllowed() }
        }
    }
    private val wire = GatewaySpeechCommunication(lease.bridge,
        { id, value -> lease.admit(); text.run(id, value) },
        { pcm, id -> lease.admit(); speech.run(pcm, id) },
        lease, chat::ownsChat)

    override val communication: SpeechCommunication = object : SpeechCommunication by wire {
        override fun subscribeAsr(listener: SpeechAsrListener) = own(wire.subscribeAsr(listener))
        override fun subscribeNlu(listener: SpeechNluListener) = own(wire.subscribeNlu(listener))
        private fun own(subscription: SpeechSubscription): SpeechSubscription {
            val handle = lease.own(AutoCloseable(subscription::unregister))
            return SpeechSubscription(handle::close)
        }
    }

    override fun observe(listener: RecognitionLeaseListener) {
        this.listener = listener
        lease.observe(object : GatewayConnectionOwner.Listener {
            override fun onDiagnostic(event: CloudConnectionDiagnostic) {
                synchronized(diagnosticLock) {
                    if (event.outcome == CloudConnectionOutcome.READY) observedReady = event.attempt
                    current?.onDiagnostic(event)
                }
            }
            override fun onConnecting() { current?.onConnecting() }
            override fun onReady(sessionId: String, recovery: SessionRecovery) {
                current?.let {
                    onSessionId(sessionId)
                    it.onReady(sessionId)
                }
            }
            override fun onLost() {
                chat.onTransportLost()
                current?.onLost()
            }
            override fun onChatReply(reply: StreamingAudioReply) = chat.onReply(reply)
            override fun onChatSpeechStarted() = chat.onSpeechStarted()
            override fun onChatFailure() = chat.onStreamFailed()
        })
    }

    override suspend fun ensureReady() {
        lease.ensureReady()
        // Another consumer may already have completed this handshake.
        synchronized(diagnosticLock) {
            val attempt = lease.readyAttempt ?: return
            val observer = current ?: return
            if (attempt > observedReady) {
                observedReady = attempt
                onSessionId(lease.sessionId)
                runCatching {
                    observer.onDiagnostic(CloudConnectionDiagnostic(attempt, CloudConnectionOutcome.STARTED))
                    observer.onDiagnostic(CloudConnectionDiagnostic(attempt, CloudConnectionOutcome.READY))
                }
            }
        }
    }

    override suspend fun startRealtimeChat(onFailure: () -> Unit, onSpeech: () -> Unit) {
        lease.admit()
        chat.startRealtimeChat(onFailure, onSpeech)
    }
    override fun appendRealtimeAudio(pcm: ByteArray) = chat.appendRealtimeAudio(pcm)
    override fun finishRealtimeChat() = chat.finishRealtimeChat()
    override fun isCurrentRealtimeOutput(generation: Long) = lease.active.get() && chat.isCurrentOutput(generation)
    override fun close() {
        listener = null
        lease.close()
    }
}
