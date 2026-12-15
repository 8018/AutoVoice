package com.autovoice.common

import java.util.logging.Level
import java.util.logging.Logger
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.gatewayclient.GatewayPayloadParser
import com.autovoice.gatewayclient.NavigationProposalWire
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicecore.ActionReply
import com.autovoice.voicecore.ProposalReply
import com.autovoice.messaging.ListenerRegistration
import com.autovoice.messaging.MessageDispatcher
import com.autovoice.messaging.MessageListener
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.GatewayMessage
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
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

private fun isForSlot(payload: JsonObject, slot: PendingSlot<*>): Boolean {
    val messageSegmentId = payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
    if (messageSegmentId == null) return true
    if (messageSegmentId != slot.segmentId) {
        logger.fine(
            "丢弃不属于当前话语的消息（segmentId=$messageSegmentId, 期望=${slot.segmentId}）",
        )
        return false
    }
    return true
}

/**
 * 网关事件桥：构造时一次性订阅 [GatewayClient.messages]（SharedFlow replay=1），
 * 按消息类型分发；ASR/NLU 模块由 VoiceEngine 的云端候选链装配并分别注册。
 * 桥只保留协议请求槽及音频流关联；错误由对应监听器通知等待槽快速失败。
 *
 * 消息关联（protocol.md §3.2）：reply / error 按 payload 中的 `segmentId` 与当前话语的等待槽对账——
 * 携带的 segmentId 与本轮不一致（上一轮迟到的消息）→ 丢弃并 Log.d；未携带 segmentId（服务端
 * 合成的传输错误 / 旧版服务端）→ 无法对账，按当前槽处理（保留快速失败语义）。同一时刻至多一个
 * 等待槽；多个重叠等待槽按 segmentId 隔离。
 *
 * TTS 槽（A3）：tts_response 走独立的 [pendingTts] 槽，与话语 reply 槽互不干扰
 * （tts 播报与话语回复是两条独立时间线），各自按 segmentId 对账。
 */
class GatewayBridge(
    private val client: GatewayClient,
    scope: CoroutineScope,
    /** Realtime 闲聊是长会话，模型回答不依赖普通话语 reply slot。 */
    private val onChatReply: (StreamingAudioReply) -> Unit = {},
    /** 模型语义 VAD 检测到用户开口：只截断播放，连续上行不停止。 */
    private val onChatSpeechStarted: () -> Unit = {},
    /** Realtime 上游断开；调用方在锁域仍有效时重建 chat_start。 */
    private val onChatFailure: () -> Unit = {},
) {
    private val dispatcher = MessageDispatcher { message, failure ->
        logger.log(Level.WARNING, "gateway listener failed: type=${message.type}", failure)
    }
    private val parser = GatewayPayloadParser()

    private class ActiveStream(
        val segmentId: String,
        val utteranceId: String,
        val chunks: Channel<ByteArray>,
        val completion: CompletableDeferred<AudioStreamEnd>,
        val held: StreamingAudioReply? = null,
    )

    private val pendingReplies = ConcurrentHashMap<String, PendingSlot<Reply>>()
    private val segmentByTurn = ConcurrentHashMap<String, String>()
    private val recentTurns = ConcurrentLinkedQueue<String>()
    private val pendingTts = ConcurrentHashMap<String, PendingSlot<AudioReply>>()
    private val activeStream = AtomicReference<ActiveStream?>(null)
    private sealed interface ChatReadyEvent {
        data class Ready(val chatId: String) : ChatReadyEvent
        data class Failed(val chatId: String, val error: GatewayRemoteException) : ChatReadyEvent
    }
    private val chatReady = Channel<ChatReadyEvent>(Channel.CONFLATED)
    private val activeChatId = AtomicReference<String?>(null)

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
        dispatcher.register(setOf("reply", "error")) { message ->
            if (message.type == "error") handleSpeechError(message)
            else replySlot(message.payload)?.let { slot ->
                if (!handleProposal(message, slot)) {
                    parser.reply(message.payload)?.let { slot.deferred.complete(it) }
                }
            }
        }
        val ttsListener = CloudTtsListener()
        val chatListener = RealtimeChatListener()
        val audioListener = CloudAudioReplyListener()
        dispatcher.register(ttsListener.messageTypes, ttsListener)
        dispatcher.register(chatListener.messageTypes, chatListener)
        dispatcher.register(audioListener.messageTypes, audioListener)
        scope.launch {
            client.messages.collect { message ->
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
        chatReady.cancel(cause)
        pendingReplies.values.forEach { it.deferred.cancel(cause) }
        pendingTts.values.forEach { it.deferred.cancel(cause) }
        pendingReplies.clear()
        pendingTts.clear()
        segmentByTurn.clear()
        recentTurns.clear()
    }

    /** Additional observers may subscribe without becoming part of the gateway transport. */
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
    internal fun replySlot(payload: JsonObject): PendingSlot<Reply>? =
        findSlot(payload, pendingReplies)?.takeIf { isForSlot(payload, it) }

    /** 注册当前话语的回复等待槽（先于发送注册，避免 reply 先到被丢）。 */
    fun newReplySlot(segmentId: String, utteranceId: String = ""): CompletableDeferred<Reply> {
        val deferred = CompletableDeferred<Reply>()
        pendingReplies[segmentId] = PendingSlot(segmentId, utteranceId, deferred)
        if (utteranceId.isNotBlank()) {
            segmentByTurn[utteranceId] = segmentId
            recentTurns.add(utteranceId)
            while (recentTurns.size > 128) {
                recentTurns.poll()?.let { old -> segmentByTurn.remove(old) }
            }
        }
        return deferred
    }

    fun segmentForTurn(turnId: String): String? = segmentByTurn[turnId]

    fun clearReplySlot(deferred: CompletableDeferred<Reply>) {
        pendingReplies.entries.firstOrNull { it.value.deferred === deferred }?.let {
            pendingReplies.remove(it.key, it.value)
        }
    }

    fun cancelStream(segmentId: String) {
        val stream = activeStream.get() ?: return
        if (stream.segmentId != segmentId || !activeStream.compareAndSet(stream, null)) return
        val error = CancellationException("audio stream cancelled: $segmentId")
        stream.chunks.close(error)
        stream.completion.completeExceptionally(error)
    }

    /** 注册独立 TTS 播报槽（tts_response 对账用，与 reply 槽隔离）。 */
    fun newTtsSlot(segmentId: String, utteranceId: String = ""): CompletableDeferred<AudioReply> {
        val deferred = CompletableDeferred<AudioReply>()
        pendingTts[segmentId] = PendingSlot(segmentId, utteranceId, deferred)
        return deferred
    }

    fun clearTtsSlot(deferred: CompletableDeferred<AudioReply>) {
        pendingTts.entries.firstOrNull { it.value.deferred === deferred }?.let {
            pendingTts.remove(it.key, it.value)
        }
    }

    fun beginChat(chatId: String) {
        require(chatId.isNotBlank())
        finishChat()
        activeChatId.set(chatId)
    }

    suspend fun awaitChatReady(chatId: String) {
        withTimeoutOrNull(8_000) {
            while (true) {
                val received = chatReady.receive()
                when (received) {
                    is ChatReadyEvent.Ready ->
                        if (received.chatId.isBlank() || received.chatId == chatId) break
                    is ChatReadyEvent.Failed ->
                        if (received.chatId.isBlank() || received.chatId == chatId) throw received.error
                }
            }
        }
            ?: throw GatewayException("chat_ready timeout")
    }

    fun finishChat() {
        activeChatId.set(null)
        activeStream.getAndSet(null)?.let { stream ->
            val stopped = CancellationException("realtime chat finished")
            stream.chunks.close(stopped)
            stream.completion.completeExceptionally(stopped)
        }
    }

    /** A malformed or unnegotiated proposal is terminal. Never retry a legacy decoder. */
    private fun handleProposal(msg: GatewayMessage, slot: PendingSlot<Reply>): Boolean {
        val body = msg.payload
        val extension = body.has("navigationProposal") || body.has("navigationContext") ||
            body["kind"]?.takeIf { it.isJsonPrimitive }?.asString == "navigation"
        val negotiated = client.supportsCapability(NavigationWire.CAPABILITY)
        if (!extension) {
            val domain = body["intent"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("domain")
            if (!negotiated || domain?.takeIf { it.isJsonPrimitive }?.asString != "navigation") return false
        }
        val proposal = if (negotiated) NavigationProposalWire.decode(msg.type, body) else null
        if (proposal == null || proposal.reference.turnId() != slot.utteranceId ||
            body["segmentId"]?.takeIf { it.isJsonPrimitive }?.asString != slot.segmentId) {
            slot.deferred.completeExceptionally(GatewayRemoteException("INVALID_PROPOSAL", "Rejected navigation frame"))
        } else {
            slot.deferred.complete(ProposalReply(GatewayMessage(msg.type, proposal.payload)))
        }
        cancelStream(slot.segmentId)
        return true
    }

    private fun handleAudioReply(msg: GatewayMessage) {
        when (msg.type) {
            "audio_reply_start" -> {
                if (msg.payload.get("chat")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
                    val segmentId = msg.payload.get("segmentId")?.asString ?: return
                    val chunks = Channel<ByteArray>(AUDIO_REPLY_QUEUE_CAPACITY)
                    val completion = CompletableDeferred<AudioStreamEnd>()
                    val reply = parser.streamStart(msg.payload, chunks, completion) ?: return
                    val stream = ActiveStream(segmentId, "", chunks, completion)
                    activeStream.getAndSet(stream)?.let { previous ->
                        val replaced = CancellationException("replaced by realtime response")
                        previous.chunks.close(replaced)
                        previous.completion.completeExceptionally(replaced)
                    }
                    onChatReply(reply)
                    return
                }
                val slot = findSlot(msg.payload, pendingReplies) ?: return
                if (!isForSlot(msg.payload, slot)) return
                val chunks = Channel<ByteArray>(AUDIO_REPLY_QUEUE_CAPACITY)
                val completion = CompletableDeferred<AudioStreamEnd>()
                val reply = parser.streamStart(msg.payload, chunks, completion) ?: return
                val stream = ActiveStream(slot.segmentId, slot.utteranceId, chunks, completion,
                    held = reply.takeIf { client.navigationProposals })
                activeStream.getAndSet(stream)?.let { previous ->
                    if (previous.held != null) pendingReplies[previous.segmentId]?.deferred?.cancel()
                    previous.chunks.close(CancellationException("replaced by a newer stream"))
                    previous.completion.completeExceptionally(
                        CancellationException("replaced by a newer stream"),
                    )
                }
                if (stream.held == null) slot.deferred.complete(reply)
            }
            "audio_reply_chunk" -> {
                val stream = activeStream.get() ?: return
                msg.binary?.let { bytes ->
                    val result = stream.chunks.trySend(bytes)
                    if (result.isFailure && !result.isClosed && activeStream.compareAndSet(stream, null)) {
                        val overflow = GatewayException("audio reply queue overflow: ${stream.segmentId}")
                        if (stream.held != null) pendingReplies[stream.segmentId]?.deferred?.completeExceptionally(overflow)
                        stream.chunks.close(overflow)
                        stream.completion.completeExceptionally(overflow)
                    }
                }
            }
            "audio_reply_end" -> {
                val slot = replySlot(msg.payload)
                if (slot != null && handleProposal(msg, slot)) return
                val stream = activeStream.get() ?: return
                val msgSegmentId = msg.payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return
                if (msgSegmentId != stream.segmentId) return
                if (activeStream.compareAndSet(stream, null)) {
                    val end = parser.streamEnd(msg.payload)
                    stream.completion.complete(end)
                    stream.chunks.close()
                    stream.held?.let { held ->
                        val navigation = end.intent?.takeIf { it.domain == "navigation" }
                        val result = if (navigation == null) held.copy(asrText = end.asrText)
                            else ActionReply(navigation, "", end.asrText)
                        slot?.deferred?.complete(result)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun handleChat(msg: GatewayMessage) {
        when (msg.type) {
            "chat_ready" -> chatReady.trySend(ChatReadyEvent.Ready(
                msg.payload.get("chatId")?.takeIf { it.isJsonPrimitive }?.asString ?: "",
            ))
            "chat_speech_started" -> {
                activeStream.getAndSet(null)?.let { stream ->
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
        val currentId = activeChatId.get() ?: return true
        val messageId = message.payload.get("chatId")?.takeIf { it.isJsonPrimitive }?.asString
        return !messageId.isNullOrBlank() && messageId != currentId
    }

    private fun handleTtsResponse(msg: GatewayMessage) {
        val slot = findSlot(msg.payload, pendingTts) ?: return
        if (!isForSlot(msg.payload, slot)) return
        parser.tts(msg.payload)?.let { slot.deferred.complete(it) }
    }

    private fun handleSpeechError(msg: GatewayMessage) {
        val code = msg.payload.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: "UNKNOWN"
        val message = msg.payload.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "网关错误"
        val error = GatewayRemoteException(code, "$message [$code]")
        if (code.startsWith("CHAT_")) {
            val chatId = msg.payload.get("chatId")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            chatReady.trySend(ChatReadyEvent.Failed(chatId, error))
            if (code == "CHAT_STREAM_FAILED" || code == "CHAT_STREAM_CLOSED") {
                finishChat()
                onChatFailure()
            }
            return
        }
        val messageSegment = msg.payload.get("segmentId")
            ?.takeIf { value -> value.isJsonPrimitive }?.asString
        val affected = if (messageSegment == null) pendingReplies.values.toList()
        else listOfNotNull(pendingReplies[messageSegment])
        affected.forEach { it.deferred.completeExceptionally(error) }
        activeStream.get()?.takeIf {
            messageSegment == null || messageSegment == it.segmentId
        }?.let { stream ->
            if (!activeStream.compareAndSet(stream, null)) return@let
            stream.chunks.close(error)
            stream.completion.completeExceptionally(error)
        }
    }

    private fun handleTtsError(msg: GatewayMessage) {
        val code = msg.payload.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: "UNKNOWN"
        if (code.startsWith("CHAT_")) return
        val message = msg.payload.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "网关错误"
        val error = GatewayRemoteException(code, "$message [$code]")
        val segmentId = msg.payload.get("segmentId")?.takeIf { it.isJsonPrimitive }?.asString
        val affected = if (segmentId == null) pendingTts.values.toList()
        else listOfNotNull(pendingTts[segmentId])
        affected.forEach { it.deferred.completeExceptionally(error) }
    }

}
