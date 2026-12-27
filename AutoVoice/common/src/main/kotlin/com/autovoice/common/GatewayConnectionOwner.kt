package com.autovoice.common

import com.autovoice.common.api.CloudConnectionDiagnostic
import com.autovoice.common.api.RecognitionLeaseFactory
import com.autovoice.common.api.GatewayTransportException
import com.autovoice.gatewayclient.*
import com.autovoice.gatewayclient.GatewayConnectionPolicy
import com.autovoice.voicecore.CloudConfig
import com.autovoice.voicecore.StreamingAudioReply
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Application-owned socket, frame collector and handshake. A consumer closes only its lease. */
class GatewayConnectionOwner(
    cfg: CloudConfig,
    scope: CoroutineScope,
    val locationProvider: () -> SpeechPosition? = { null },
    newsEnabled: Boolean = false,
    captureNavigation: ((String) -> com.autovoice.protocol.navigation.NavigationWire.Reference)? = null,
    captureContext: ((String) -> Map<String, Any>?)? = null,
    taskContext: Boolean = false,
    turnTerminal: Boolean = false,
    ticketProvider: (suspend () -> com.autovoice.common.invite.VoiceTicket)? = null,
    onAccessError: (String) -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val leases = CopyOnWriteArrayList<Lease>()
    private val transportScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val client = GatewayClientFactory.create(
        newsEnabled = newsEnabled,
        navigationProposals = captureNavigation != null,
        turnContext = captureContext != null,
        taskContext = taskContext,
        turnTerminal = turnTerminal,
        ticketProvider = ticketProvider, onAccessError = onAccessError,
        url = cfg.gatewayUrl, deviceId = cfg.deviceId, authToken = cfg.authToken,
        policy = GatewayConnectionPolicy(connectTimeoutMs = 3_000, reconnectAttempts = 0),
    )
    suspend fun previewRoutes(
        id: String, origin: NavigationRouteCoordinate?, destination: NavigationRouteCoordinate,
        waypoints: List<NavigationRouteCoordinate>, preference: String,
    ) = client.previewNavigationRoutes(id, origin, destination, waypoints, preference)

    val supportsNavigationEdit: Boolean get() = client.supportsCapability(GatewayClient.NAVIGATION_EDIT_CAPABILITY)
    val supportsTaskContext: Boolean get() = client.supportsCapability(GatewayClient.TASK_CONTEXT_CAPABILITY)

    private val protocol = GatewayProtocolSender(
        client, captureNavigation = captureNavigation, captureContext = captureContext,
    )
    private val bridge = GatewayBridge(client, transportScope,
        { reply -> notifyLeases { onChatReply(reply) } },
        { notifyLeases { onChatSpeechStarted() } },
        { notifyLeases { onChatFailure() } },
    )
    private val session = GatewaySession(client, transportScope,
        onDiagnostic = { diagnostic -> notifyLeases { onDiagnostic(diagnostic) } },
        onConnecting = { notifyLeases { onConnecting() } },
        onReady = { id, recovery -> notifyLeases { onReady(id, recovery) } },
        onLost = { notifyLeases { onLost() } },
    )

    interface Listener {
        fun onDiagnostic(event: CloudConnectionDiagnostic) {}
        fun onConnecting() {}
        fun onReady(sessionId: String, recovery: SessionRecovery) {}
        fun onLost() {}
        fun onChatReply(reply: StreamingAudioReply) {}
        fun onChatSpeechStarted() {}
        fun onChatFailure() {}
    }

    inner class Lease internal constructor(listener: Listener) : AutoCloseable {
        @Volatile internal var listener: Listener = listener
            private set

        fun observe(listener: Listener) {
            admit()
            this.listener = listener
        }

        // Keep the loss-only adapter with Listener so its default method bridges track API changes.
        internal fun observeLost(callback: () -> Unit) = observe(object : Listener {
            override fun onLost() {
                if (active.get()) callback()
            }
        })

        internal val active = AtomicBoolean(true)

        // No transport or callback runs under the subscriptions monitor.
        internal fun admit() {
            if (!active.get()) throw GatewayTransportException("gateway lease is closed")
        }

        private val subscriptions = mutableSetOf<AutoCloseable>()

        internal fun own(handle: AutoCloseable): AutoCloseable = register(handle, closeOnDetach = true)

        /** A settled request detaches its hook without retiring itself. */
        internal fun onClose(action: () -> Unit): AutoCloseable =
            register(AutoCloseable(action), closeOnDetach = false)

        private fun register(handle: AutoCloseable, closeOnDetach: Boolean): AutoCloseable {
            synchronized(subscriptions) {
                if (active.get()) {
                    subscriptions.add(handle)
                    return AutoCloseable {
                        if (synchronized(subscriptions) { subscriptions.remove(handle) } && closeOnDetach) handle.close()
                    }
                }
            }
            handle.close()
            throw GatewayTransportException("gateway lease is closed")
        }

        val client get() = this@GatewayConnectionOwner.client
        val bridge get() = this@GatewayConnectionOwner.bridge
        val protocol get() = this@GatewayConnectionOwner.protocol
        val ready get() = active.get() && session.ready
        val sessionId get() = session.sessionId
        val connectionEpoch get() = if (active.get()) session.connectionEpoch else null
        val readyAttempt get() = if (active.get()) session.currentReadyAttempt else null
        suspend fun ensureReady() {
            admit()
            session.ensureReady()
            admit()
        }
        fun transportFailed(error: Throwable) {
            if (active.get()) session.transportFailed(error)
        }
        override fun close() {
            if (!active.getAndSet(false)) return
            leases.remove(this)
            val handles = synchronized(subscriptions) { subscriptions.toList().also { subscriptions.clear() } }
            handles.forEach { handle ->
                runCatching { handle.close() }.onFailure {
                    Logger.getLogger(GatewayConnectionOwner::class.java.name).log(Level.WARNING, "Lease cleanup failed", it)
                }
            }
        }
    }

    private fun notifyLeases(callback: Listener.() -> Unit) {
        for (lease in leases) {
            if (lease.active.get()) runCatching { lease.listener.callback() }.onFailure {
                Logger.getLogger("GatewayConnectionOwner").log(Level.WARNING, "gateway observer failed", it)
            }
        }
    }

    @Synchronized fun acquire(listener: Listener = object : Listener {}) : Lease {
        check(!closed.get()) { "gateway owner is closed" }
        return Lease(listener).also(leases::add)
    }

    fun recognitionLeases(onSessionId: (String) -> Unit): RecognitionLeaseFactory = RecognitionLeaseFactory {
        val lease = acquire()
        try {
            GatewayRecognitionLease(lease, transportScope, locationProvider, onSessionId)
        } catch (error: Throwable) {
            lease.close()
            throw error
        }
    }

    fun clockOffsetMs(): Long = client.clockOffsetMs()

    /** The connection owns the protocol sessionId; DM-local ids are mapped at this boundary. */
    fun publishTaskContext(originRecordId: String, ver: Int, domain: String, context: Map<String, Any?>): Boolean {
        val sessionId = session.sessionId
        return sessionId.isNotBlank() && supportsTaskContext &&
            protocol.publishTaskContext(sessionId, originRecordId, ver, domain, context)
    }

    fun closeTaskContext(originRecordId: String, ver: Int, reason: String? = null): Boolean {
        val sessionId = session.sessionId
        return sessionId.isNotBlank() && supportsTaskContext &&
            protocol.closeTaskContext(sessionId, originRecordId, ver, reason)
    }

    suspend fun navigationQuery(payload: Map<String, Any?>): NavigationProposalWire.Message? =
        if (closed.get()) null else bridge.navigationQuery(payload)

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        leases.forEach { it.close() }
        session.close()
        bridge.close()
        transportScope.cancel()
    }
}
