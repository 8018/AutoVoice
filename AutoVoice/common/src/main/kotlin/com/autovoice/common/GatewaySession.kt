package com.autovoice.common

import com.autovoice.gatewayclient.EpochFailure
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CloudConnectionOutcome { STARTED, READY, FAILED, LOST }
data class CloudConnectionDiagnostic(val attempt: Long, val outcome: CloudConnectionOutcome)

/** Its socket has already been retired by connect(), even if a later attempt is now ready. */
private class GatewayHandshakeException(cause: GatewayException) :
    GatewayException(cause.message ?: "gateway handshake failed", cause)

/** Serializes handshakes and associates readiness and loss with their connection attempt. */
class GatewaySession(
    private val client: GatewayClient,
    private val scope: CoroutineScope,
    private val onDiagnostic: (CloudConnectionDiagnostic) -> Unit,
    private val onConnecting: () -> Unit,
    private val onReady: (String, SessionRecovery) -> Unit,
    private val onLost: () -> Unit,
) : AutoCloseable {
    private val connectLock = Mutex()
    private val stateLock = Any()
    @Volatile private var closed = false
    private var attempt = 0L
    private var readyAttempt = 0L
    @Volatile var sessionId = ""
        private set
    @Volatile private var readyEpoch: Long? = null
    val connectionEpoch: Long? get() = readyEpoch?.takeIf { it == client.connectionEpoch && !closed }
    val ready: Boolean get() = connectionEpoch != null

    val currentReadyAttempt: Long?
        get() = synchronized(stateLock) { readyAttempt.takeIf { it > 0 && ready } }

    private fun report(id: Long, outcome: CloudConnectionOutcome) {
        if (!closed) runCatching { onDiagnostic(CloudConnectionDiagnostic(id, outcome)) }
    }

    private fun lost(epoch: Long) {
        val lost = synchronized(stateLock) {
            if (readyEpoch != epoch) return
            sessionId = ""
            readyEpoch = null
            readyAttempt.also { readyAttempt = 0 }
        }
        scope.launch {
            if (synchronized(stateLock) { closed || attempt != lost }) return@launch
            report(lost, CloudConnectionOutcome.LOST)
            if (synchronized(stateLock) { !closed && attempt == lost }) onLost()
        }
    }

    suspend fun ensureReady() = connectLock.withLock {
        check(!closed) { "gateway owner is closed" }
        if (ready) return@withLock
        val id = synchronized(stateLock) {
            readyEpoch = null
            readyAttempt = 0
            ++attempt
        }
        report(id, CloudConnectionOutcome.STARTED)
        sessionId = ""
        onConnecting()
        try {
            client.connect()
            val frame = client.readyFrame ?: throw GatewayException("connection lost during handshake")
            val session = frame.payload.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw GatewayException("ready 事件缺少 sessionId")
            synchronized(stateLock) {
                check(!closed) { "gateway owner is closed" }
                if (client.connectionEpoch != frame.connectionEpoch) throw GatewayException("connection lost during handshake")
                sessionId = session
                readyAttempt = id
                readyEpoch = frame.connectionEpoch
            }
            client.onEpochClosed(frame.connectionEpoch) { epoch, _ -> lost(epoch) }
            if (!ready) throw GatewayException("connection lost during handshake")
            report(id, CloudConnectionOutcome.READY)
            onReady(session, SessionRecovery.parse(frame.payload))
        } catch (error: Throwable) {
            if (closed) client.disconnect()
            report(id, CloudConnectionOutcome.FAILED)
            if (error is GatewayException) throw GatewayHandshakeException(error)
            throw error
        }
    }

    fun transportFailed(error: Throwable) {
        // A delayed failure without an originating socket cannot revoke a resumed session.
        if (error is EpochFailure) client.disconnect(error.epoch)
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            sessionId = ""
            readyEpoch = null
            readyAttempt = 0
        }
        client.disconnect()
    }
}
