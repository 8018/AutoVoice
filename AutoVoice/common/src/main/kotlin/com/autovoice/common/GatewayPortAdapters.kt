package com.autovoice.common

import com.autovoice.common.api.ContentStreamGatewayPort
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.common.api.SpeechSubscription
import com.autovoice.common.api.TtsGatewayPort
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.GatewayMessage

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
        // Admission is the linearization point. Never hold a lock over callbacks or transport I/O.
        private fun admit() {
            if (!lease.active.get()) throw GatewayTransportException("gateway lease is closed")
        }

        override val connectionEpoch: Long? get() = lease.connectionEpoch
        override fun contentTarget(turnId: String): Pair<Long, String>? =
            if (lease.active.get()) lease.bridge.contentTarget(turnId) else null

        override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable {
            admit()
            return lease.own(lease.client.onEpochClosed(epoch) { id, cause ->
                if (lease.active.get()) onClosed(id, cause.portFailure())
            })
        }

        override fun register(types: Set<String>, listener: (GatewayMessage) -> Unit): SpeechSubscription {
            admit()
            val registration = lease.bridge.register(types) { if (lease.active.get()) listener(it) }
            val handle = lease.own(AutoCloseable { registration.unregister() })
            return SpeechSubscription { handle.close() }
        }

        private inline fun send(action: () -> Unit) {
            admit()
            sendContent(action)
        }

        override fun newsStart(segmentId: String, turnId: String, epoch: Long) =
            send { lease.protocol.newsStart(segmentId, turnId, epoch) }
        override fun travelStart(segmentId: String, turnId: String, epoch: Long) =
            send { lease.protocol.travelStart(segmentId, turnId, epoch) }
        override fun cancelTurn(segmentId: String, reason: String, epoch: Long) =
            send { lease.protocol.cancelTurn(segmentId, reason, epoch) }
        override fun observeLost(onLost: () -> Unit) {
            admit()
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
): TtsGatewayPort = object : TtsGatewayPort {
    override val supportsPcmTts: Boolean get() = protocol.supportsPcmTts
    override suspend fun ensureReady() {
        try {
            ensureReady.invoke()
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway error", error)
        }
    }
    override fun requireEpoch(): Long = try {
        bridge.requireEpoch()
    } catch (error: GatewayException) {
        throw GatewayTransportException(error.message ?: "gateway epoch unavailable", error)
    }
    override fun register(types: Set<String>, listener: (GatewayMessage) -> Unit): SpeechSubscription {
        val registration = bridge.register(types, listener)
        return SpeechSubscription { registration.unregister() }
    }
    override fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable =
        bridge.onEpochClosed(epoch) { id, cause -> onClosed(id, cause.portFailure()) }
    override fun sendPcmTtsRequest(text: String, ttsId: String, turnId: String?, epoch: Long) {
        try {
            protocol.tts(text, ttsId, turnId, stream = true, epoch = epoch)
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway tts send failed", error)
        }
    }
    override suspend fun requestAudioTts(text: String, ttsId: String, turnId: String?, epoch: Long): AudioReply {
        return try {
            val slot = bridge.newTtsSlot(ttsId, turnId.orEmpty(), epoch)
            try {
                protocol.tts(text, ttsId, turnId, epoch = epoch)
                slot.await()
            } finally {
                bridge.clearTtsSlot(slot)
            }
        } catch (error: GatewayException) {
            throw GatewayTransportException(error.message ?: "gateway tts request failed", error)
        }
    }
}

fun GatewayConnectionOwner.Lease.asTtsGatewayPort(): TtsGatewayPort =
    ttsGatewayPort(bridge, protocol, ::ensureReady)
