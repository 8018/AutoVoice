package com.autovoice.gatewayclient

import com.autovoice.voicecore.GatewayMessage
import com.autovoice.protocol.navigation.NavigationWire
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 网关连接失败（重试耗尽 / 等待 ready 超时 / 传输错误）时抛出。
 */
open class GatewayException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class GatewayConnectionState {
    DISCONNECTED,
    CONNECTING,
    READY,
    CLOSING,
}

/**
 * AutoVoiceServer 网关 WebSocket 客户端（shared/protocol.md §5 时序）。
 *
 * 会话流程：`connect()` 建立连接并发送 hello（payload 字段照 protocol.md §3.1；
 * sessionId 不预生成——服务端权威，由 ready 回执下发），收到 ready 后返回；
 * 之后服务端文本/二进制帧进入 [messages]。该类不理解 audio、TTS、ASR、NLU 或业务
 * message type；上层协议通过两个 [send] 重载发送帧。
 *
 * 断线重连：仅在 [connect] 内重试（指数退避 backoffBaseMs 翻倍，默认 1s/2s/4s，
 * 最多 [maxRetries] 次重试），仍失败抛 [GatewayException]。`disconnect()` 幂等。
 */
class GatewayClient(
    private val url: String,
    private val transport: GatewaySocketTransport,
    private val gson: Gson = Gson(),
    private val connectTimeoutMs: Long = 5_000,
    private val backoffBaseMs: Long = 1_000,
    private val maxRetries: Int = 3,
    /** 网关鉴权凭据（M5）：非空时注入 hello 帧（服务器 auth-enabled 时必填）。 */
    private val deviceId: String? = null,
    private val authToken: String? = null,
    private val newsEnabled: Boolean = false,
    val navigationProposals: Boolean = false,
    private val turnContext: Boolean = false,
    private val taskContext: Boolean = false,
    private val turnTerminal: Boolean = false,
    private val ticketProvider: (suspend () -> com.autovoice.common.invite.VoiceTicket)? = null,
    private val onAccessError: (String) -> Unit = {},
) {
    companion object {
        private const val EVENT_CAPACITY = 65 // replay + 64 pending
        private const val BACKPRESSURE_MS = 500L
        const val TURN_TERMINAL_CAPABILITY = "turn_terminal_v1"
        const val TURN_CONTEXT_CAPABILITY = "turn_context_v1"
        const val NAVIGATION_EDIT_CAPABILITY = "navigation_edit_v1"
        const val TASK_CONTEXT_CAPABILITY = "task_context_v1"
        /** protocol.md §3.1 hello 的客户端标识。 */
        const val CLIENT_NAME = "autovoice-android"

        /** protocol.md §3.1 hello 的协议版本（v1.2：行程草稿）。 */
        const val PROTOCOL_VERSION = "1.2"
    }

    // One bounded FIFO per collector. Clear retired backlog before a resumed hello,
    // even if an observer is still suspended processing a previously delivered frame.
    private class Subscription(val required: Boolean) {
        val queue = Channel<GatewayMessage>(EVENT_CAPACITY)
    }
    private val subscribers = mutableSetOf<Subscription>()
    private var replay: GatewayMessage? = null

    /** Optional diagnostics. Overflow detaches this collector with CancellationException. */
    val messages = subscribe(required = false)

    /** Protocol dispatch must receive every frame in order or fail the connection. */
    internal val orderedMessages = subscribe(required = true)

    private fun subscribe(required: Boolean): Flow<GatewayMessage> = flow {
        val subscription = Subscription(required)
        val queue = subscription.queue
        synchronized(connectionLock) {
            replay?.let { queue.trySend(it) }
            subscribers.add(subscription)
        }
        try {
            for (message in queue) {
                val valid = synchronized(connectionLock) {
                    message.connectionEpoch == current?.id || message === lastDisconnect
                }
                if (valid) emit(message)
            }
        } finally {
            synchronized(connectionLock) { subscribers.remove(subscription) }
            queue.cancel()
        }
    }

    private fun publish(owner: ConnectionEpoch, message: GatewayMessage) {
        val targets = synchronized(connectionLock) {
            if (current !== owner) return
            replay = message
            subscribers.toList()
        }
        // A send can resume an unconfined observer inline. Never invoke it under the socket lock.
        val blocked = targets.filter { subscription ->
            if (subscription.queue.trySend(message).isSuccess) return@filter false
            if (subscription.required) return@filter true
            synchronized(connectionLock) { subscribers.remove(subscription) }
            subscription.queue.cancel(CancellationException("gateway observer buffer full"))
            false
        }
        if (blocked.isEmpty()) return
        // A remote close is read on this very thread. Fail the epoch instead of
        // silently skipping PCM or parking the reader indefinitely.
        val delivered = runBlocking {
            withTimeoutOrNull(BACKPRESSURE_MS) {
                for (subscription in blocked) {
                    if (owner.closed.isCompleted) break
                    try {
                        select<Unit> {
                            owner.closed.onJoin { }
                            subscription.queue.onSend(message) { }
                        }
                    } catch (cancelled: CancellationException) {
                        if (synchronized(connectionLock) { subscription in subscribers }) throw cancelled
                    }
                }
                true
            }
        }
        if (delivered == null && retire(owner, GatewayException("gateway event buffer full"))) {
            owner.socket?.cancel()
        }
    }

    private val mutableConnectionState = MutableStateFlow(GatewayConnectionState.DISCONNECTED)
    val connectionState: StateFlow<GatewayConnectionState> = mutableConnectionState.asStateFlow()

    private val connectMutex = Mutex()

    private val connectionLock = Any()
    private var current: ConnectionEpoch? = null
    private var lastDisconnect: GatewayMessage? = null

    val connectionEpoch: Long? get() = readyFrame?.connectionEpoch

    /** Register before sending. A racing close (even before registration) is delivered once. */
    fun onEpochClosed(epoch: Long, callback: (Long, Throwable) -> Unit): AutoCloseable {
        val owner = synchronized(connectionLock) { current?.takeIf { it.id == epoch } }
        if (owner == null) {
            callback(epoch, EpochFailure(epoch, "connection already retired"))
            return AutoCloseable {}
        }
        val handle = owner.closed.invokeOnCompletion { cause ->
            runCatching { callback(epoch, requireNotNull(cause)) }
                .onFailure { java.util.logging.Logger.getLogger("GatewayClient").warning("close observer failed") }
        }
        return AutoCloseable { handle.dispose() }
    }

    private fun socketFor(epoch: Long): GatewaySocket? = synchronized(connectionLock) {
        current?.takeIf { it.id == epoch && connectionEpoch == epoch }?.socket
    }

    // The snapshot is the write commitment. Never look up a replacement socket during I/O.
    fun sendIfCurrent(epoch: Long, frame: String): Boolean = socketFor(epoch)?.send(frame) == true
    fun sendIfCurrent(epoch: Long, frame: ByteArray): Boolean = socketFor(epoch)?.send(frame) == true

    /**
     * 设备端与服务器墙钟偏移（ms）：ready 携带 serverTime 时按
     * `serverTime + RTT/2 − 本地时刻` 估算（RTT ≈ hello→ready 往返，对称假设）；
     * 服务器未携带 serverTime（旧服务端）→ 恒 0（不做换算）。每次成功握手刷新。
     */
    @Volatile
    private var clockOffsetMs = 0L

    /** 首次握手由服务端生成；重连 hello 回带以恢复同一会话上下文。 */
    @Volatile
    private var serverSessionId: String? = null

    /** D02b：会话恢复凭据（ready 签发,独立于 sessionId）；重连 hello 与 sessionId 一同回带。 */
    @Volatile
    private var serverResumeToken: String? = null

    /** The handshake response is independent of the latest message replayed to subscribers. */
    @Volatile internal var readyFrame: GatewayMessage? = null
        private set

    /** Negotiated capabilities belong to the current socket only, never to a resumed session. */
    @Volatile
    private var serverCapabilities: Set<String> = emptySet()

    fun supportsCapability(capability: String): Boolean = synchronized(connectionLock) {
        val ready = serverCapabilities
        if (mutableConnectionState.value != GatewayConnectionState.READY || capability !in ready) return false
        return when (capability) {
            NavigationWire.CAPABILITY -> navigationProposals
            TURN_CONTEXT_CAPABILITY -> turnContext
            TASK_CONTEXT_CAPABILITY -> taskContext
            TURN_TERMINAL_CAPABILITY -> turnTerminal
            NAVIGATION_EDIT_CAPABILITY -> navigationProposals && turnContext &&
                NavigationWire.CAPABILITY in ready && TURN_CONTEXT_CAPABILITY in ready
            else -> true
        }
    }

    /** 当前存储的会话 ID（服务端签发）；null = 尚未握手或会话已被清除。 */
    fun currentSessionId(): String? = serverSessionId

    /** 清除存储的会话上下文（会话级错误 SESSION_EXPIRED / SESSION_RECOVER_DENIED 后调用）。 */
    fun clearSessionContext() = synchronized(connectionLock) {
        serverSessionId = null
        serverResumeToken = null
    }

    /** 当前时钟偏移（ms）：telemetry 打戳时 `本地时间 + offset` 换算为服务器时钟。 */
    fun clockOffsetMs(): Long = clockOffsetMs

    /**
     * Transport-only text send API. Protocol/business layers own message names and payload shape.
     */
    fun send(type: String, payload: Map<String, Any?> = emptyMap()) {
        sendAt(requireEpoch(), type, payload)
    }

    internal fun requireEpoch() = connectionEpoch ?: throw GatewayException("not connected")

    internal fun sendAt(epoch: Long, type: String, payload: Map<String, Any?>) {
        require(type.isNotBlank()) { "message type must not be blank" }
        sendEncoded(gson.toJson(mapOf("type" to type, "payload" to payload)), epoch)
    }

    /** Transport-only binary send API; framing semantics belong to the protocol layer. */
    fun send(bytes: ByteArray) {
        sendAt(requireEpoch(), bytes)
    }

    internal fun sendAt(epoch: Long, bytes: ByteArray) {
        if (!sendIfCurrent(epoch, bytes)) throw EpochFailure(epoch, "send binary frame failed: websocket not open")
    }

    /**
     * 建立连接并等待 ready 后返回。
     *
     * 每次尝试：open → 发 hello → 等 ready（connectTimeoutMs 内未到即失败）。
     * 失败按指数退避重试（1s/2s/4s…），超过 [maxRetries] 次重试仍失败抛 [GatewayException]；
     * 协程取消原样传播（不吞）。
     */
    suspend fun connect() = connectMutex.withLock {
        if (mutableConnectionState.value == GatewayConnectionState.READY && connectionEpoch != null) return
        var attempt = 0
        while (true) {
            try {
                doConnect()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt >= maxRetries) {
                    throw GatewayException(
                        "connect to $url failed after ${attempt + 1} attempts: ${e.message}",
                        e,
                    )
                }
                attempt++
                delay(backoffBaseMs * (1L shl (attempt - 1)))
            }
        }
    }

    /** 断开连接（幂等）：发送 1000 正常关闭帧；未连接时为 no-op。 */
    fun disconnect() = disconnect(null)

    internal fun disconnect(expected: Long?) {
        val owner = synchronized(connectionLock) { current } ?: return
        if (expected != null && expected != owner.id) return
        if (retire(owner, GatewayException("client disconnect"))) owner.socket?.close(1000, "client disconnect")
    }

    private fun retire(owner: ConnectionEpoch, cause: Throwable, diagnostic: GatewayMessage? = null): Boolean {
        val targets = synchronized(connectionLock) {
            if (current !== owner) return false
            current = null
            lastDisconnect = diagnostic
            replay = diagnostic
            readyFrame = null
            serverCapabilities = emptySet()
            mutableConnectionState.value = GatewayConnectionState.DISCONNECTED
            subscribers.toList()
        }
        val error = EpochFailure(owner.id, "connection retired", cause)
        owner.ready.completeExceptionally(error)
        owner.closed.completeExceptionally(error)
        if (diagnostic != null) targets.forEach { it.queue.trySend(diagnostic) }
        return true
    }

    private var sessionDevice: String? = null

    private suspend fun doConnect() {
        val owner = synchronized(connectionLock) {
            check(current == null)
            // The previous socket can leave a full FIFO, including a suspended sender.
            // No new producer exists yet, so only retired frames are drained.
            for (subscription in subscribers) while (subscription.queue.tryReceive().isSuccess) Unit
            lastDisconnect = null
            replay = null
            ConnectionEpoch().also {
                current = it
                mutableConnectionState.value = GatewayConnectionState.CONNECTING
            }
        }
        fun accepts(socket: GatewaySocket) = synchronized(connectionLock) {
            current === owner && (owner.socket == null || owner.socket === socket)
        }
        val listener = GatewayListener(
            { publish(owner, it) }, gson, owner.ready, owner.id, ::accepts,
            { socket, error, message -> if (accepts(socket)) retire(owner, error, message) },
            { synchronized(connectionLock) { if (current === owner) clearSessionContext() } },
            onAccessError,
        )
        var opened: GatewaySocket? = null
        try {
            val ticket = ticketProvider?.let { issue ->
                require(url.startsWith("wss://"))
                issue().also {
                    require(it.deviceId.isNotBlank() && it.ticket.isNotBlank())
                    if (sessionDevice != it.deviceId) clearSessionContext()
                    sessionDevice = it.deviceId
                }
            }
            val ws = transport.open(url, listener)
            opened = ws
            synchronized(connectionLock) {
                if (current !== owner) throw GatewayException("connection retired during open")
                owner.socket = ws
            }
            val hello = helloFrame(ticket?.deviceId ?: deviceId, ticket?.ticket ?: authToken)
            val t0 = System.currentTimeMillis()
            if (!accepts(ws) || !ws.send(hello)) throw GatewayException("hello send failed")
            val readyMsg = withTimeoutOrNull(connectTimeoutMs) { owner.ready.await() }
                ?: throw GatewayException("timeout waiting for ready within ${connectTimeoutMs}ms")
            synchronized(connectionLock) {
                if (current !== owner) throw GatewayException("websocket disconnected before ready completed")
                // 时钟同步：ready 带 serverTime（服务器墙钟毫秒）→ 估算时钟偏移；
                // RTT ≈ hello→ready 往返（服务器处理微秒级可忽略），对称假设误差 ±RTT/2
                val t1 = System.currentTimeMillis()
                readyMsg.payload["serverTime"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.let { clockOffsetMs = it.asLong + (t1 - t0) / 2 - t1 }
                serverSessionId = readyMsg.payload["sessionId"]
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    ?.takeIf { it.isNotBlank() } ?: throw GatewayException("ready 事件缺少 sessionId")
                readyMsg.payload["resumeToken"]?.takeIf { it.isJsonPrimitive }?.asString
                    ?.takeIf { it.isNotBlank() }?.let { serverResumeToken = it }
                serverCapabilities = readyMsg.payload.get("capabilities")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { value -> value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
                    ?.toSet() ?: emptySet()
                readyFrame = readyMsg
                mutableConnectionState.value = GatewayConnectionState.READY
            }
        } catch (e: Exception) {
            retire(owner, e)
            opened?.cancel()
            throw e
        }
    }

    /** hello 文本帧：payload 字段照 protocol.md §3.1；sessionId 服务端权威，客户端不预生成。 */
    private fun helloFrame(deviceId: String?, authToken: String?): String =
        gson.toJson(
            mapOf(
                "type" to "hello",
                "payload" to buildMap {
                    put("client", CLIENT_NAME)
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("capabilities", buildList {
                        addAll(listOf("realtime_chat_v1", "markdown_reply", "tts_pcm_v1", NAVIGATION_ROUTE_PREVIEW_CAPABILITY))
                        if (newsEnabled) add("news_stream_v1")
                        if (navigationProposals) addAll(listOf(NavigationWire.CAPABILITY, "text_recognition_v1"))
                        if (turnContext) add(TURN_CONTEXT_CAPABILITY)
                        if (turnTerminal) add(TURN_TERMINAL_CAPABILITY)
                        if (taskContext) add(TASK_CONTEXT_CAPABILITY)
                        if (navigationProposals && turnContext) add(NAVIGATION_EDIT_CAPABILITY)
                    })
                    // 仅回带服务端此前签发的 ID；首次连接仍不由客户端预生成。
                    serverSessionId?.let { put("sessionId", it) }
                    // D02b：会话恢复凭据随 sessionId 一同回带（凭据绝不进日志/遥测）
                    serverResumeToken?.let { put("resumeToken", it) }
                    // M5 鉴权：配置了凭据才带（auth-disabled 网关保持老 hello 形态）
                    deviceId?.let { put("deviceId", it) }
                    authToken?.let { put("authToken", it) }
                },
            ),
        )

    internal fun sendEncoded(frame: String, epoch: Long = connectionEpoch ?: throw GatewayException("not connected")) {
        if (!sendIfCurrent(epoch, frame)) throw EpochFailure(epoch, "send failed: websocket not open")
    }
}
