package com.autovoice.app

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewayNavigationContext
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayConnectionState
import com.autovoice.voicebusiness.navigation.NavigationTaskContextRef

/** Navigation task context uses the shared gateway transport but owns its own message contract. */
internal class GatewayNavigationContextChannel(
    bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val client: GatewayClient,
    private val isReady: () -> Boolean,
    private val sessionId: () -> String,
    private val onMissing: (NavigationTaskContextRef) -> Unit,
) : AutoCloseable {
    private val listener = bridge.register(
        setOf("navigation_context_result"),
        NavigationContextListener { onMissing(it) },
    )

    fun publish(context: NavigationTaskContextRef) {
        val sid = sessionId()
        if (!isReady() || sid.isBlank() || client.connectionState.value != GatewayConnectionState.READY) return
        protocol.navigationSelection(sid, context.toGatewayContext())
    }

    override fun close() = listener.unregister()
}

internal fun NavigationTaskContextRef.toGatewayContext() =
    GatewayNavigationContext(taskId, revision, interactionId, selectionId, active)
