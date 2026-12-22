package com.autovoice.gatewayclient

import com.autovoice.voicecore.GatewayMessage
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred

/**
 * WebSocket transport events → GatewayClient 桥接（Task 15）。
 *
 * 职责：
 *  - 文本帧解析为 [GatewayMessage]（统一信封 `{"type":..., "payload":{...}}`）后挂起式 emit 进事件流；
 *  - ready 帧同步完成 [GatewayClient.connect] 等待的 [CompletableDeferred]；
 *  - 服务端 error 帧（如 BAD_HELLO）在握手阶段出现 = 握手必然失败：立即让 deferred 失败，
 *    不等 connectTimeoutMs（否则端侧把协议错误误判成超时，走降级路径）；
 *  - 传输失败（[onFailure]）/ 连接关闭（[onClosed]）时向事件流合成 error 事件
 *    （code=CONNECTION_FAILED / CONNECTION_CLOSED），并让等待 ready 的 deferred 立即失败
 *    —— 连接失败快速暴露，不必等超时。
 *
 * 每连接一个实例，由 [GatewayClient.connect] 创建；事件流实例在多次连接间共享。
 */
internal class GatewayListener(
    private val publish: (GatewayMessage) -> Unit,
    private val gson: Gson = Gson(),
    private val ready: CompletableDeferred<GatewayMessage>,
    private val epoch: Long,
    private val accepts: (GatewaySocket) -> Boolean,
    private val onDisconnected: (GatewaySocket, Throwable, GatewayMessage) -> Unit,
    private val onSessionContextInvalidated: () -> Unit = {},
    private val onAccessError: (String) -> Unit = {},
) : GatewaySocketListener {

    /** D02b：会话级错误码——存储的 sessionId/resumeToken 已失效,须清除后全新握手。 */
    companion object {
        private val SESSION_LEVEL_ERRORS = setOf("SESSION_EXPIRED", "SESSION_RECOVER_DENIED", "DEVICE_REVOKED")
    }

    override fun onText(socket: GatewaySocket, text: String) {
        if (!accepts(socket)) return
        val msg = parseFrame(text)
        val emitted = msg ?: errorFrame("BAD_FRAME", "unparseable frame: $text")
        // Preserve protocol ordering and never drop S2S PCM when the consumer is slower
        // than the transport callback thread. Backpressure here naturally pauses socket reads.
        publish(emitted)
        if (emitted.type == "ready") {
            // connect 等待方可能已超时/取消：complete 返回 false 时忽略即可
            ready.complete(emitted)
        } else if (emitted.type == "error") {
            val code = emitted.payload["code"]?.takeIf { it.isJsonPrimitive }?.asString
            if (code != null) onAccessError(code)
            if (code in SESSION_LEVEL_ERRORS) {
                // 会话已被服务端判失效:清除本地会话上下文,下次连接全新握手
                onSessionContextInvalidated()
            }
            // 握手阶段的 error（BAD_HELLO 等）= 握手已失败，快速失败不等超时
            ready.completeExceptionally(
                GatewayException("handshake rejected: ${emitted.payload["code"]} ${emitted.payload["message"]}"),
            )
        }
    }

    override fun onBinary(socket: GatewaySocket, bytes: ByteArray) {
        if (!accepts(socket)) return
        publish(GatewayMessage("audio_reply_chunk", JsonObject(), bytes, epoch))
    }

    override fun onFailure(socket: GatewaySocket, error: Throwable) {
        onDisconnected(socket, error, errorFrame("CONNECTION_FAILED", error.message ?: "websocket failure"))
    }

    override fun onClosing(socket: GatewaySocket, code: Int, reason: String) {
        onClosed(socket, code, reason)
        socket.close(code, reason)
    }

    override fun onClosed(socket: GatewaySocket, code: Int, reason: String) {
        // Revocation and quota termination of an active stream can arrive as close-only.
        if (accepts(socket) && reason in setOf("DEVICE_REVOKED", "QUOTA_EXCEEDED", "ACCESS_UNAVAILABLE", "TOO_MANY_CONNECTIONS", "BAD_AUTH")) {
            if (reason == "DEVICE_REVOKED") onSessionContextInvalidated()
            onAccessError(reason)
        }
        val detail = "code=$code reason=$reason"
        onDisconnected(socket, GatewayException("connection closed: $detail"), errorFrame("CONNECTION_CLOSED", detail))
    }

    /** `{"type":..., "payload":{...}}` 信封解析；JSON 非法或 type 缺失 → null。 */
    private fun parseFrame(text: String): GatewayMessage? =
        try {
            val root = gson.fromJson(text, JsonObject::class.java)
            val type = root.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
            val payload = root.getAsJsonObject("payload") ?: JsonObject()
            GatewayMessage(type, payload, connectionEpoch = epoch)
        } catch (e: Exception) {
            null
        }

    private fun errorFrame(code: String, message: String): GatewayMessage {
        val payload = JsonObject().apply {
            addProperty("code", code)
            addProperty("message", message)
        }
        return GatewayMessage("error", payload, connectionEpoch = epoch)
    }
}
