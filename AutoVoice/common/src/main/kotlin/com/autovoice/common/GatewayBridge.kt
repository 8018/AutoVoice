package com.autovoice.common

import com.autovoice.common.api.TurnRetired
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.gatewayclient.GatewayPayloadParser
import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.messaging.ListenerRegistration
import com.autovoice.messaging.MessageDispatcher
import com.autovoice.messaging.MessageListener
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.ProposalReply
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val AUDIO_REPLY_QUEUE_CAPACITY = 64
private val logger = Logger.getLogger(GatewayBridge::class.java.name)

/** Gateway application error, distinct from a transport disconnect. */
class GatewayRemoteException(val code: String, message: String) : GatewayException(message)

internal class PendingSlot<T>(
    val segmentId: String,
    val utteranceId: String,
    val deferred: CompletableDeferred<T>,
    val epoch: Long,
)

/** Correlate an inbound message with one request slot; missing id is accepted only if unambiguous. */
private fun <T> findSlot(
    payload: JsonObject,
    slots: ConcurrentHashMap<String, PendingSlot<T>>,
): PendingSlot<T>? {
    val segmentId = payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
    if (segmentId != null) return slots[segmentId]
    return slots.values.singleOrNull()
}

/**
 * Dispatch shared transport events by epoch and exact segment. Legacy untagged replies
 * may use a single unambiguous wait. Control frames always require the full identity.
 * Business content, chat and standalone TTS have independent lifetimes.
 */
class GatewayBridge(
    private val client: GatewayClient,
    scope: CoroutineScope,
    /** Realtime 闲聊是长会话，模型回答不依赖普通话语 reply slot。 */
    private val onChatReply: (StreamingAudioReply) -> Unit = {},
    /** 模型语义 VAD 检测到用户开口：只截断播放，连续上行不停止。 */
    private val onChatSpeechStarted: () -> Unit = {},
    /** Realtime 上游断开；当前连接许可随之失效。 */
    private val onChatFailure: () -> Unit = {},
    waitClockNanos: () -> Long = System::nanoTime,
) {
    private val dispatcher = MessageDispatcher { message, failure ->
        logger.log(Level.WARNING, "gateway listener failed: type=${message.type}", failure)
    }
    private val parser = GatewayPayloadParser()

    private class ActiveStream(
        val segmentId: String,
        val chunks: Channel<ByteArray>,
        val completion: CompletableDeferred<AudioStreamEnd>,
        val epoch: Long,
        val wait: TurnWaitRegistry.Wait? = null,
        val held: StreamingAudioReply? = null,
        var end: AudioStreamEnd? = null,
    )

    internal val waits = TurnWaitRegistry(client, scope, waitClockNanos)
    private val segmentByTurn = LinkedHashMap<String, Pair<Long, String>>()
    private val streams = ConcurrentHashMap<String, ActiveStream>()
    // Untagged PCM belongs only to the last start. Never fall back to a previous stream.
    private val binaryTarget = AtomicReference<ActiveStream?>(null)
    private val pendingTts = ConcurrentHashMap<String, PendingSlot<AudioReply>>()
    private val chatStream = AtomicReference<ActiveStream?>(null)
    private class Chat(val id: String, val epoch: Long) {
        val ready = CompletableDeferred<Unit>()
        var hook: AutoCloseable? = null
    }
    @Volatile private var chatOwner: Chat? = null

    /** TTS response listener is independent from ASR/NLU; error is intentionally multi-cast. */
    private inner class CloudTtsListener : MessageListener {
        val messageTypes = setOf("tts_response", "error")
        override fun onMessage(message: GatewayMessage) {
            if (message.type == "tts_response") handleTtsResponse(message) else handleTtsError(message)
        }
    }

    private inner class RealtimeChatListener : MessageListener {
        val messageTypes = setOf("chat_ready", "chat_speech_started")
        override fun onMessage(message: GatewayMessage) = handleChat(message)
    }

    /** Audio response stream is shared by ordinary NLU replies and realtime chat. */
    private inner class CloudAudioReplyListener : MessageListener {
        val messageTypes = setOf("audio_reply_start", "audio_reply_chunk", "audio_reply_end")
        override fun onMessage(message: GatewayMessage) = handleAudioReply(message)
    }

    init {
        dispatcher.register(setOf("turn_terminal")) { waits.terminal(it.payload, it.connectionEpoch) }
        dispatcher.register(setOf("reply", "error")) { message ->
            if (message.type == "error") handleSpeechError(message)
            else replySlot(message)?.let { slot ->
                if (!handleProposal(message, slot)) {
                    parser.reply(message.payload)?.let { slot.succeed(it) }
                }
            }
        }
        val ttsListener = CloudTtsListener()
        val chatListener = RealtimeChatListener()
        val audioListener = CloudAudioReplyListener()
        dispatcher.register(ttsListener.messageTypes, ttsListener)
        dispatcher.register(chatListener.messageTypes, chatListener)
        dispatcher.register(audioListener.messageTypes, audioListener)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            client.orderedMessages.collect { message ->
                if (client.navigationProposals && message.type == "reply_partial" &&
                    message.payload["chat"]?.asBoolean != true) return@collect
                if (!isStaleChatMessage(message)) dispatcher.dispatch(message)
            }
        }
    }

    /** Complete pending waiters when the application retires the transport. */
    fun close() {
        val cause = CancellationException("gateway owner closed")
        finishChat()
        waits.close()
        pendingTts.values.forEach { it.deferred.cancel(cause) }
        pendingTts.clear()
        synchronized(segmentByTurn) { segmentByTurn.clear() }
    }

    /** Synchronous ordered protocol handlers must return promptly. Use client.messages for optional diagnostics. */
    fun register(types: Set<String>, listener: MessageListener): ListenerRegistration =
        dispatcher.register(types, listener)

    /** Read-only, scoped to this socket. Never reconnect or replay a query. */
    suspend fun navigationQuery(payload: Map<String, Any?>): NavigationProposalWire.Message? {
        if (!client.supportsCapability(NavigationWire.CAPABILITY)) return null
        val ready = client.readyFrame ?: return null
        val sessionId = client.currentSessionId() ?: return null
        if ("sessionId" in payload && payload["sessionId"] != sessionId) return null
        val encoded = try {
            NavigationProposalWire.encode("navigation_query", payload + ("sessionId" to sessionId))
        } catch (_: IllegalArgumentException) { return null }
        val sent = com.google.gson.JsonParser.parseString(encoded).asJsonObject["payload"].asJsonObject
        val result = CompletableDeferred<NavigationProposalWire.Message>()
        val registration = register(setOf("navigation_query_result")) { response ->
            if (ready !== client.readyFrame) return@register
            val body = response.payload
            if (listOf("sessionId", "operationId", "queryRef", "action", "navigationContext").any {
                    sent[it] != body[it]
                }) return@register
            val message = NavigationProposalWire.decode(response.type, body) ?: return@register
            if (body["action"].asString == "REVALIDATE" && body["status"].asString == "VALID" &&
                body["evidenceRefs"] != sent["evidenceRefs"]) return@register
            result.complete(message)
        }
        return try {
            if (ready !== client.readyFrame) return null
            client.sendEncoded(encoded)
            withTimeoutOrNull(8_000L) { result.await() }?.takeIf { ready === client.readyFrame }
        } catch (_: GatewayException) {
            null
        } finally {
            registration.unregister()
            result.cancel()
        }
    }

    /** Protocol-level request correlation; semantic interpretation belongs to cloud speech engines. */
    internal fun progressTurn(message: GatewayMessage, lease: GatewayConnectionOwner.Lease? = null): String? = when (message.type) {
        "pending", "reply_partial" -> waits.progressTurn(message.payload, message.connectionEpoch, asr = false, lease = lease)
        "asr_turn_started", "asr_partial" -> waits.progressTurn(message.payload, message.connectionEpoch, asr = true, lease = lease)
        else -> null
    }

    private fun replySlot(message: GatewayMessage) =
        waits.find(message.payload, message.connectionEpoch, legacy = true)?.takeIf { it.awaitingReply() }

    fun newReplySlot(segmentId: String, utteranceId: String = ""): CompletableDeferred<Reply> {
        // The legacy two-ID API also decodes ordinary text replies whose three IDs coincide.
        // Production text submissions always register their actual independent requestId.
        val wait = waits.open(segmentId, utteranceId, legacyReply = true)
        try {
            bind(wait)
        } catch (failure: Throwable) {
            wait.fail(failure)
        }
        return wait.deferred
    }

    internal fun bind(wait: TurnWaitRegistry.Wait): Long {
        val epoch = wait.bind()
        if (wait.utteranceId.isNotBlank()) synchronized(segmentByTurn) {
            val entry = epoch to wait.segmentId
            segmentByTurn.remove(wait.utteranceId)
            segmentByTurn[wait.utteranceId] = entry
            if (segmentByTurn.size > 128) segmentByTurn.remove(segmentByTurn.keys.first())
            wait.deferred.invokeOnCompletion { error ->
                if (error != null) synchronized(segmentByTurn) { segmentByTurn.remove(wait.utteranceId, entry) }
            }
        }
        return epoch
    }

    fun segmentForTurn(turnId: String): String? = contentTarget(turnId)?.second

    fun contentTarget(turnId: String): Pair<Long, String>? = synchronized(segmentByTurn) {
        segmentByTurn[turnId]?.takeIf { it.first == client.connectionEpoch }
    }

    fun clearReplySlot(deferred: CompletableDeferred<Reply>) = waits.clear(deferred)

    fun cancelStream(segmentId: String) {
        streams[segmentId]?.wait?.fail(TurnRetired("stream cancelled"))
    }

    fun requireEpoch() = client.requireEpoch()

    fun onEpochClosed(epoch: Long, callback: (Long, Throwable) -> Unit) =
        client.onEpochClosed(epoch, callback)

    fun newTtsSlot(segmentId: String, utteranceId: String = "", epoch: Long = requireEpoch()): CompletableDeferred<AudioReply> {
        val deferred = CompletableDeferred<AudioReply>()
        val slot = PendingSlot(segmentId, utteranceId, deferred, epoch)
        pendingTts.compute(segmentId) { _, current ->
            if (client.connectionEpoch != epoch) throw GatewayException("TTS connection retired")
            check(current?.epoch != epoch) { "duplicate TTS segment" }
            slot
        }
        val hook = client.onEpochClosed(epoch) { _, error -> deferred.completeExceptionally(error) }
        deferred.invokeOnCompletion {
            pendingTts.remove(segmentId, slot)
            hook.close()
        }
        return deferred
    }

    fun clearTtsSlot(deferred: CompletableDeferred<AudioReply>) {
        pendingTts.entries.firstOrNull { it.value.deferred === deferred }?.let {
            if (pendingTts.remove(it.key, it.value)) deferred.cancel()
        }
    }

    internal fun ownsChat(id: String, epoch: Long): Boolean =
        chatOwner?.let { it.id == id && it.epoch == epoch && client.connectionEpoch == epoch } == true

    @Synchronized fun beginChat(chatId: String, epoch: Long = requireEpoch()) {
        require(chatId.isNotBlank())
        if (epoch != client.connectionEpoch) throw GatewayException("chat connection retired")
        finishChat()
        val owner = Chat(chatId, epoch)
        chatOwner = owner
        owner.hook = client.onEpochClosed(epoch) { _, _ -> finishChat(owner) }
    }

    suspend fun awaitChatReady(chatId: String) {
        val owner = chatOwner?.takeIf { it.id == chatId }
            ?: throw CancellationException("chat replaced")
        withTimeoutOrNull(10_000) { owner.ready.await() }
            ?: throw GatewayException("chat_ready timeout")
    }

    fun finishChat(chatId: String? = null) {
        chatOwner?.takeIf { chatId == null || it.id == chatId }?.let { finishChat(it) }
    }

    @Synchronized private fun finishChat(owner: Chat) {
        if (chatOwner !== owner) return
        chatOwner = null
        owner.hook?.close()
        owner.ready.cancel()
        stopChatStream()
    }

    private fun stopChatStream() {
        chatStream.getAndSet(null)?.let { stream ->
            binaryTarget.compareAndSet(stream, null)
            val stopped = CancellationException("realtime chat finished")
            stream.chunks.cancel(stopped)
            stream.completion.completeExceptionally(stopped)
        }
    }

    /** Only negotiated proposals may carry navigation. Reject direct actions on every connection. */
    private fun handleProposal(msg: GatewayMessage, slot: TurnWaitRegistry.Wait): Boolean {
        val body = msg.payload
        val extension = body.has("navigationProposal") || body.has("navigationContext") ||
            body["kind"]?.takeIf { it.isJsonPrimitive }?.asString == "navigation"
        val negotiated = client.supportsCapability(NavigationWire.CAPABILITY)
        if (!extension) {
            val domain = body["intent"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("domain")
            if (domain?.takeIf { it.isJsonPrimitive }?.asString != "navigation") return false
        }
        val proposal = if (negotiated) NavigationProposalWire.decode(msg.type, body) else null
        if (proposal == null || proposal.reference.turnId() != slot.utteranceId ||
            body["segmentId"]?.takeIf { it.isJsonPrimitive }?.asString != slot.segmentId) {
            slot.fail(GatewayRemoteException("INVALID_PROPOSAL", "Rejected navigation frame"))
        } else {
            slot.succeed(ProposalReply(GatewayMessage(msg.type, proposal.payload)))
        }
        return true
    }

    private fun handleAudioReply(msg: GatewayMessage) {
        if (msg.connectionEpoch != client.connectionEpoch) return
        when (msg.type) {
            "audio_reply_start" -> {
                binaryTarget.set(null)
                val chat = msg.payload["chat"]?.asBoolean == true
                val slot = if (chat) null else replySlot(msg) ?: return
                val segment = slot?.segmentId ?: msg.payload.id("segmentId") ?: return
                val chunks = Channel<ByteArray>(AUDIO_REPLY_QUEUE_CAPACITY)
                val completion = CompletableDeferred<AudioStreamEnd>()
                val reply = parser.streamStart(msg.payload, chunks, completion) ?: return
                val stream = ActiveStream(segment, chunks, completion,
                    msg.connectionEpoch, slot, reply.takeIf { !chat && client.navigationProposals })
                if (slot == null) {
                    synchronized(this) {
                        if (matchingChat(msg) == null) return
                        chatStream.getAndSet(stream)?.let { previous ->
                            val replaced = CancellationException("replaced by realtime response")
                            previous.chunks.close(replaced)
                            previous.completion.completeExceptionally(replaced)
                        }
                        binaryTarget.set(stream)
                        onChatReply(reply)
                    }
                    return
                }
                if (streams.putIfAbsent(segment, stream) != null) return
                binaryTarget.set(stream)
                val accepted = slot.beginStream(reply.takeIf { stream.held == null }) { failure ->
                    streams.remove(segment, stream)
                    binaryTarget.compareAndSet(stream, null)
                    val end = stream.end
                    if (failure == null && end != null) {
                        chunks.close()
                        completion.complete(end)
                    } else {
                        val cause = failure ?: TurnRetired("stream replaced by result")
                        if (failure != null) synchronized(segmentByTurn) {
                            segmentByTurn.remove(slot.utteranceId, msg.connectionEpoch to segment)
                        }
                        chunks.cancel(CancellationException("audio stream stopped", cause))
                        completion.completeExceptionally(cause)
                    }
                }
                if (accepted) {
                    chunks.invokeOnClose { cause ->
                        if (cause != null) slot.fail(TurnRetired("content consumer closed"))
                    }
                } else {
                    streams.remove(segment, stream)
                    binaryTarget.compareAndSet(stream, null)
                }
            }
            "audio_reply_chunk" -> {
                val stream = binaryTarget.get()?.takeIf { it.epoch == msg.connectionEpoch } ?: return
                val bytes = msg.binary?.takeIf { it.isNotEmpty() } ?: return
                if (stream.wait?.progress() == false) return
                if (stream.chunks.trySend(bytes).isFailure) {
                    val overflow = GatewayException("audio reply queue overflow")
                    stream.wait?.fail(overflow)
                    if (chatStream.compareAndSet(stream, null)) {
                        binaryTarget.compareAndSet(stream, null)
                        stream.chunks.close(overflow)
                        stream.completion.completeExceptionally(overflow)
                    }
                }
            }
            "audio_reply_end" -> {
                val segment = msg.payload.id("segmentId") ?: return
                val slot = waits.find(msg.payload, msg.connectionEpoch)
                if (slot != null && slot.pending && handleProposal(msg, slot)) return
                val end = parser.streamEnd(msg.payload)
                if (slot != null) {
                    val stream = streams[segment]?.takeIf { it.wait === slot } ?: return
                    stream.end = end
                    slot.end(stream.held?.copy(asrText = end.asrText))
                } else {
                    val stream = chatStream.get() ?: return
                    if (segment != stream.segmentId || stream.epoch != msg.connectionEpoch ||
                        !chatStream.compareAndSet(stream, null)) return
                    binaryTarget.compareAndSet(stream, null)
                    stream.chunks.close()
                    stream.completion.complete(end)
                }
            }
        }
    }

    @Synchronized private fun handleChat(msg: GatewayMessage) {
        val owner = matchingChat(msg) ?: return
        when (msg.type) {
            "chat_ready" -> owner.ready.complete(Unit)
            "chat_speech_started" -> {
                chatStream.getAndSet(null)?.let { stream ->
                    binaryTarget.compareAndSet(stream, null)
                    val interrupted = CancellationException("user speech started")
                    stream.chunks.close(interrupted)
                    stream.completion.completeExceptionally(interrupted)
                }
                onChatSpeechStarted()
            }
            else -> Unit
        }
    }

    /** Old servers omit chatId; tagged frames from a new server must match the current chat. */
    private fun isStaleChatMessage(message: GatewayMessage): Boolean {
        val chat = message.type == "chat_ready" || message.type == "chat_speech_started" ||
            message.payload.get("chat")?.takeIf { it.isJsonPrimitive }?.asBoolean == true ||
            (message.type == "error" && message.payload.get("code")
                ?.takeIf { it.isJsonPrimitive }?.asString?.startsWith("CHAT_") == true)
        if (!chat) return false
        return matchingChat(message) == null
    }

    private fun matchingChat(message: GatewayMessage): Chat? {
        val owner = chatOwner ?: return null
        val messageId = message.payload.get("chatId")?.takeIf { it.isJsonPrimitive }?.asString
        if (client.supportsCapability("realtime_chat_v1")) {
            if (messageId != owner.id) return null
            val session = message.payload.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString
            if ((message.type == "chat_ready" || session != null) && session != client.currentSessionId()) return null
        }
        return owner.takeIf { it.epoch == message.connectionEpoch && it.epoch == client.connectionEpoch &&
            (messageId.isNullOrBlank() || messageId == it.id) }
    }

    private fun handleTtsResponse(msg: GatewayMessage) {
        val slot = findSlot(msg.payload, pendingTts) ?: return
        if (slot.epoch != msg.connectionEpoch) return
        parser.tts(msg.payload)?.let { slot.deferred.complete(it) }
    }

    private fun handleSpeechError(msg: GatewayMessage) {
        val code = msg.payload.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: "UNKNOWN"
        val message = msg.payload.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "网关错误"
        val error = GatewayRemoteException(code, "$message [$code]")
        if (code.startsWith("CHAT_")) {
            synchronized(this) {
                val owner = matchingChat(msg) ?: return
                owner.ready.completeExceptionally(error)
                if (client.supportsCapability("realtime_chat_v1") || code == "CHAT_STREAM_FAILED" || code == "CHAT_STREAM_CLOSED") {
                    if (chatOwner !== owner) return
                    stopChatStream()
                    onChatFailure()
                }
            }
            return
        }
        val transport = code == "CONNECTION_FAILED" || code == "CONNECTION_CLOSED"
        if (transport) waits.failEpoch(msg.connectionEpoch, error)
        else waits.find(msg.payload, msg.connectionEpoch)?.fail(error)
    }

    private fun handleTtsError(msg: GatewayMessage) {
        val code = msg.payload.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: "UNKNOWN"
        if (code.startsWith("CHAT_")) return
        val message = msg.payload.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "网关错误"
        val error = GatewayRemoteException(code, "$message [$code]")
        val segmentId = msg.payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
        val affected = if (segmentId == null && code.startsWith("CONNECTION_")) {
            pendingTts.values.filter { it.epoch == msg.connectionEpoch }
        } else listOfNotNull(segmentId?.let(pendingTts::get))
        affected.filter { it.epoch == msg.connectionEpoch }
            .forEach { it.deferred.completeExceptionally(error) }
    }

}
