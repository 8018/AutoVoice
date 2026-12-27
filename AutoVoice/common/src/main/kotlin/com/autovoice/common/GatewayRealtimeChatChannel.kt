package com.autovoice.common

import java.util.logging.Logger
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voicecore.StreamingAudioReply
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout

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
    private var failed: () -> Unit = {}
    private var speech: () -> Unit = {}
    private val generation = AtomicLong(0)
    private class Chat(val id: String, val session: String, val epoch: Long) {
        var hook: AutoCloseable? = null
        val start = System.nanoTime()
        var frames = 0L
        fun trace(event: String) {
            Logger.getLogger("GatewayRealtimeChat").info(
                "chat=$id session=${session.hashCode().toUInt().toString(16)} epoch=$epoch event=$event " +
                    "ms=${(System.nanoTime() - start) / 1_000_000} frames=$frames")
        }
    }
    @Volatile private var active: Chat? = null

    private fun Chat.current() = bridge.ownsChat(id, epoch)

    internal fun ownsChat(): Boolean = desired && active?.current() == true

    fun isCurrentOutput(outputGeneration: Long): Boolean =
        desired && ready && active?.current() == true && generation.get() == outputGeneration

    fun onReply(reply: StreamingAudioReply): Unit = synchronized(bridge) {
        if (desired && ready && active?.current() == true) {
            val responseId = UUID.randomUUID().toString()
            active?.trace("response_${generation.get()}_$responseId")
            onReply(generation.get(), responseId, reply)
        }
    }

    // Loss diagnostics may arrive after a replacement handshake.
    fun onTransportLost(): Unit = synchronized(bridge) {
        val owner = active ?: return
        if (owner.epoch != client.connectionEpoch) onStreamFailed()
    }

    fun onStreamFailed(): Unit = synchronized(bridge) {
        if (active == null) return
        desired = false
        active?.trace("stream_failed")
        release(true)
        failed()
    }

    fun onSpeechStarted() = synchronized(bridge) {
        if (desired && ready && active?.current() == true) speech()
    }

    suspend fun startRealtimeChat(onFailure: () -> Unit = {}, onSpeech: () -> Unit = {}) {
        val token = synchronized(bridge) {
            failed = onFailure
            speech = onSpeech
            desired = true
            release(true)
            generation.incrementAndGet()
        }
        withTimeout(10_000) { connect(token) }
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
                owner.trace("start")
                protocol.chatStart(owner.session, owner.id, owner.epoch)
            }
            bridge.awaitChatReady(owner.id)
            synchronized(bridge) {
                if (active !== owner || !owner.current()) {
                    throw CancellationException("realtime chat exited before ready")
                }
                ready = true
                owner.trace("ready")
            }
        } catch (failure: Exception) {
            synchronized(bridge) {
                if (active === owner) {
                    owner.trace("open_failed_${failure.javaClass.simpleName}")
                    release(true)
                }
            }
            throw failure
        }
    }

    fun appendRealtimeAudio(pcm: ByteArray): Unit = synchronized(bridge) {
        val owner = active ?: return
        if (ready && pcm.isNotEmpty() && owner.current()) {
            try {
                protocol.chatAudio(pcm, owner.epoch)
                owner.frames += pcm.size / 2
                if (owner.frames == (pcm.size / 2).toLong() && owner.frames > 0) owner.trace("first_upload")
            } catch (failure: Exception) {
                onStreamFailed()
                throw failure
            }
        }
    }

    fun finishRealtimeChat(): Unit = synchronized(bridge) {
        generation.incrementAndGet()
        failed = {}
        speech = {}
        desired = false
        release(true)
    }

    private fun release(sendFinish: Boolean) {
        ready = false
        val owner = active ?: return
        active = null
        owner.trace("finish")
        owner.hook?.close()
        if (sendFinish && owner.current()) runCatching {
            protocol.chatFinish(owner.session, owner.id, owner.epoch)
        }
        bridge.finishChat(owner.id)
    }
}
