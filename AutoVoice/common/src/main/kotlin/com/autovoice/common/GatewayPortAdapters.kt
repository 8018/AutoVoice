package com.autovoice.common

import com.autovoice.common.api.ContentStreamGatewayPort
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.common.api.TtsGatewayPort
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.AudioReply
import com.autovoice.common.api.ContentFrame
import com.autovoice.common.api.PcmEvent

private fun Throwable.portFailure(): Throwable =
    if (this is GatewayException) GatewayTransportException(message ?: "gateway error", this) else this

private inline fun sendContent(send: () -> Unit) {
    try {
        send()
    } catch (error: GatewayException) {
        throw error.portFailure()
    }
}

/** Adapts a leased GatewayConnectionOwner to :business's transport-agnostic ContentStreamGatewayPort. */
fun GatewayConnectionOwner.openContentStreamPort(): ContentStreamGatewayPort {
    val lease = acquire()
    return object : ContentStreamGatewayPort {
        override val connectionEpoch: Long? get() = lease.connectionEpoch
        override fun contentTarget(turnId: String): Pair<Long, String>? =
            if (lease.active.get()) lease.bridge.contentTarget(turnId) else null

        override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable {
            lease.admit()
            return lease.own(lease.client.onEpochClosed(epoch) { id, cause ->
                if (lease.active.get()) onClosed(id, cause.portFailure())
            })
        }

        override fun onNews(listener: (ContentFrame) -> Unit) = subscribe("news_stream", listener)
        override fun onDocument(listener: (ContentFrame) -> Unit) = subscribe("document_stream", listener)

        private fun subscribe(type: String, listener: (ContentFrame) -> Unit): SpeechSubscription {
            lease.admit()
            val registration = lease.bridge.register(setOf(type)) { if (lease.active.get()) it.contentFrame()?.let(listener) }
            val handle = lease.own(AutoCloseable { registration.unregister() })
            return SpeechSubscription { handle.close() }
        }

        private inline fun send(action: () -> Unit) {
            lease.admit()
            sendContent(action)
        }

        override fun newsStart(segmentId: String, turnId: String, epoch: Long) =
            send { lease.protocol.newsStart(segmentId, turnId, epoch) }
        override fun travelStart(segmentId: String, turnId: String, epoch: Long) =
            send { lease.protocol.travelStart(segmentId, turnId, epoch) }
        override fun cancelTurn(segmentId: String, reason: String, epoch: Long) =
            send { lease.protocol.cancelTurn(segmentId, reason, epoch) }
        override fun observeLost(onLost: () -> Unit) {
            lease.admit()
            lease.observe(object : GatewayConnectionOwner.Listener {
                override fun onLost() {
                    if (lease.active.get()) onLost()
                }
            })
        }
        override fun close() {
            lease.close()
        }
    }
}

/** Adapts a gateway bridge + protocol sender pair to :tts's transport-agnostic TtsGatewayPort. */
fun ttsGatewayPort(
    bridge: GatewayBridge,
    protocol: GatewayProtocolSender,
    ensureReady: suspend () -> Unit,
): TtsGatewayPort = adaptTts(bridge, protocol, null, ensureReady)

private fun adaptTts(
    bridge: GatewayBridge,
    protocol: GatewayProtocolSender,
    lease: GatewayConnectionOwner.Lease?,
    ensureReady: suspend () -> Unit,
): TtsGatewayPort = object : TtsGatewayPort {
    override val supportsPcmTts: Boolean get() = lease?.active?.get() != false && protocol.supportsPcmTts
    override suspend fun ensureReady() {
        try {
            ensureReady.invoke()
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway error", error)
        }
    }
    override fun requireEpoch(): Long = try {
        lease?.admit()
        bridge.requireEpoch()
    } catch (error: GatewayException) {
        throw GatewayTransportException(error.message ?: "gateway epoch unavailable", error)
    }
    override fun onPcm(segmentId: String, listener: (PcmEvent) -> Unit): SpeechSubscription {
        lease?.admit()
        val registration = bridge.register(setOf("tts_response", "error")) {
            if (lease?.active?.get() != false) it.pcmEvent(segmentId)?.let(listener)
        }
        val handle = AutoCloseable { registration.unregister() }
        val owned = lease?.own(handle) ?: handle
        return SpeechSubscription { owned.close() }
    }

    override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable {
        lease?.admit()
        val notified = java.util.concurrent.atomic.AtomicBoolean()
        fun fail(cause: Throwable) {
            if (notified.compareAndSet(false, true)) onClosed(epoch, cause)
        }
        val hook = bridge.onEpochClosed(epoch) { _, cause -> fail(cause.portFailure()) }
        if (lease == null) return hook
        return lease.own(AutoCloseable {
            hook.close()
            if (!lease.active.get()) fail(GatewayTransportException("gateway lease is closed"))
        })
    }

    override fun sendPcmTtsRequest(text: String, ttsId: String, turnId: String?, epoch: Long) {
        try {
            lease?.admit()
            protocol.tts(text, ttsId, turnId, stream = true, epoch = epoch)
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway tts send failed", error)
        }
    }
    override suspend fun requestAudioTts(text: String, ttsId: String, turnId: String?, epoch: Long): AudioReply {
        return try {
            lease?.admit()
            val slot = bridge.newTtsSlot(ttsId, turnId.orEmpty(), epoch)
            var owner: AutoCloseable? = null
            try {
                owner = lease?.own(AutoCloseable {
                    if (!lease.active.get()) slot.completeExceptionally(GatewayTransportException("gateway lease is closed"))
                })
                lease?.admit()
                protocol.tts(text, ttsId, turnId, epoch = epoch)
                slot.await()
            } finally {
                owner?.close()
                bridge.clearTtsSlot(slot)
            }
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway tts request failed", error)
        }
    }
}

fun GatewayConnectionOwner.Lease.asTtsGatewayPort(): TtsGatewayPort =
    adaptTts(bridge, protocol, this, ::ensureReady)
