package com.autovoice.gatewayclient

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Transport lifecycle policy. No speech or business protocol settings belong here. */
data class GatewayConnectionPolicy(
    val pingIntervalMs: Long = 15_000,
    val connectTimeoutMs: Long = 3_000,
    val reconnectAttempts: Int = 0,
    val reconnectBackoffMs: Long = 1_000,
)

object GatewayClientFactory {
    fun create(
        url: String,
        deviceId: String?,
        authToken: String?,
        newsEnabled: Boolean = false,
        policy: GatewayConnectionPolicy = GatewayConnectionPolicy(),
        navigationProposals: Boolean = false,
        turnContext: Boolean = false,
        taskContext: Boolean = false,
        turnTerminal: Boolean = false,
        ticketProvider: (suspend () -> com.autovoice.common.invite.VoiceTicket)? = null,
        onAccessError: (String) -> Unit = {},
    ): GatewayClient = GatewayClient(
        newsEnabled = newsEnabled,
        navigationProposals = navigationProposals,
        turnContext = turnContext,
        taskContext = taskContext,
        turnTerminal = turnTerminal,
        ticketProvider = ticketProvider, onAccessError = onAccessError,
        url = url,
        transport = OkHttpGatewaySocketTransport(
            OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false)
                .pingInterval(policy.pingIntervalMs, TimeUnit.MILLISECONDS)
                .build(),
        ),
        deviceId = deviceId,
        authToken = authToken,
        connectTimeoutMs = policy.connectTimeoutMs,
        backoffBaseMs = policy.reconnectBackoffMs,
        maxRetries = policy.reconnectAttempts,
    )
}
