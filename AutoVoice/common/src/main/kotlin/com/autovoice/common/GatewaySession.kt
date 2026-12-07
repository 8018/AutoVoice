package com.autovoice.common

import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayConnectionState
import com.autovoice.gatewayclient.GatewayException
import kotlinx.coroutines.CoroutineScope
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
    scope: CoroutineScope,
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
    val ready: Boolean get() = sessionId.isNotBlank() && client.connectionState.value == GatewayConnectionState.READY

    val currentReadyAttempt: Long?
        get() = synchronized(stateLock) { readyAttempt.takeIf { it > 0 && ready } }

    private fun report(id: Long, outcome: CloudConnectionOutcome) {
        if (!closed) runCatching { onDiagnostic(CloudConnectionDiagnostic(id, outcome)) }
    }

    private val observer = observeConnectionLoss(scope, client.connectionState) {
        val lost = synchronized(stateLock) {
            if (readyAttempt == 0L || client.connectionState.value == GatewayConnectionState.READY) return@observeConnectionLoss
            sessionId = ""
            readyAttempt.also { readyAttempt = 0 }
        }
        report(lost, CloudConnectionOutcome.LOST)
        onLost()
    }

    suspend fun ensureReady() = connectLock.withLock {
        check(!closed) { "gateway owner is closed" }
        if (ready) return@withLock
        val id = synchronized(stateLock) {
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
                if (client.connectionState.value != GatewayConnectionState.READY) throw GatewayException("connection lost during handshake")
                sessionId = session
                readyAttempt = id
            }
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
        if (error is GatewayHandshakeException) return
        val lost = synchronized(stateLock) {
            if (readyAttempt == 0L) return
            sessionId = ""
            readyAttempt.also { readyAttempt = 0 }
        }
        report(lost, CloudConnectionOutcome.LOST)
        client.disconnect()
        onLost()
    }

    override fun close() {
        synchronized(stateLock) {
            closed = true
            sessionId = ""
            readyAttempt = 0
        }
        observer.cancel()
        client.disconnect()
    }
}
