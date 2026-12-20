package com.autovoice.common

import java.util.logging.Logger
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voicecore.StreamingAudioReply
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Realtime transport owns chat generation/readiness; the app DM owns whether the chat domain is selected. */
class GatewayRealtimeChatChannel(
    private val client: GatewayClient,
    private val bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val scope: CoroutineScope,
    private val ensureReady: suspend () -> Unit,
    private val sessionId: () -> String,
    private val onReply: (Long, String, StreamingAudioReply) -> Unit,
) {
    @Volatile private var desired = false
    @Volatile private var ready = false
    private var reconnecting: Long? = null
    private val generation = AtomicLong(0)
    private class Chat(val id: String, val session: String, val epoch: Long) {
        var hook: AutoCloseable? = null
    }
    @Volatile private var active: Chat? = null

    private fun Chat.current() = bridge.ownsChat(id, epoch)

    fun isCurrentOutput(outputGeneration: Long): Boolean =
        desired && ready && active?.current() == true && generation.get() == outputGeneration

    fun onReply(reply: StreamingAudioReply): Unit = synchronized(bridge) {
        if (desired && ready && active?.current() == true) {
            onReply(generation.get(), UUID.randomUUID().toString(), reply)
        }
    }

    // Loss diagnostics may arrive after a replacement handshake.
    fun onTransportLost(): Unit = synchronized(bridge) {
        val owner = active ?: return
        if (owner.epoch != client.connectionEpoch) onStreamFailed()
    }

    fun onStreamFailed(): Unit = synchronized(bridge) {
        if (active == null) return
        val retryInProgress = !ready && reconnecting == generation.get()
        release(false)
        if (!desired || retryInProgress) return
        val failed = generation.incrementAndGet()
        reconnecting = failed
        reconnect(failed)
    }

    private fun reconnect(failed: Long) {
        scope.launch {
            try {
                var delayMs = 500L
                repeat(3) {
                    delay(delayMs)
                    if (!desired || generation.get() != failed) return@launch
                    val recovered = runCatching { connect(failed) }.isSuccess
                    if (recovered) return@launch
                    delayMs *= 2
                }
                Logger.getLogger("GatewayRealtimeChat").warning("realtime chat reconnect exhausted")
            } finally {
                synchronized(bridge) { if (reconnecting == failed) reconnecting = null }
            }
        }
    }

    suspend fun startRealtimeChat() {
        val token = synchronized(bridge) {
            desired = true
            release(true)
            generation.incrementAndGet()
        }
        connect(token)
    }

    private suspend fun connect(token: Long) {
        ensureReady()
        val owner = synchronized(bridge) {
            if (!desired || generation.get() != token) throw CancellationException("chat replaced")
            val epoch = client.requireEpoch()
            val session = sessionId()
            if (session.isBlank() || client.connectionEpoch != epoch) throw CancellationException("session replaced")
            Chat(UUID.randomUUID().toString(), session, epoch).also { active = it }
        }
        try {
            synchronized(bridge) {
                if (active !== owner) throw CancellationException("chat replaced")
                bridge.beginChat(owner.id, owner.epoch)
                owner.hook = client.onEpochClosed(owner.epoch) { _, _ ->
                    synchronized(bridge) { if (active === owner) onStreamFailed() }
                }
                protocol.chatStart(owner.session, owner.id, owner.epoch)
            }
            bridge.awaitChatReady(owner.id)
            synchronized(bridge) {
                if (active !== owner || !owner.current()) {
                    throw CancellationException("realtime chat exited before ready")
                }
                ready = true
            }
        } catch (failure: Exception) {
            synchronized(bridge) { if (active === owner) release(true) }
            throw failure
        }
    }

    fun appendRealtimeAudio(pcm: ByteArray): Unit = synchronized(bridge) {
        val owner = active ?: return
        if (ready && pcm.isNotEmpty() && owner.current()) {
            protocol.chatAudio(pcm, owner.epoch)
        }
    }

    fun finishRealtimeChat(): Unit = synchronized(bridge) {
        generation.incrementAndGet()
        desired = false
        release(true)
    }

    private fun release(sendFinish: Boolean) {
        ready = false
        val owner = active ?: return
        active = null
        owner.hook?.close()
        if (sendFinish && owner.current()) runCatching {
            protocol.chatFinish(owner.session, owner.id, owner.epoch)
        }
        bridge.finishChat(owner.id)
    }
}
