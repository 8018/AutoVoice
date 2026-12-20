package com.autovoice.gatewayclient

import com.autovoice.voicecore.GatewayMessage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred

/** One physical open, including callbacks that race the return of open(). */
internal class ConnectionEpoch {
    private companion object {
        val sequence = AtomicLong()
    }

    val id = sequence.incrementAndGet()
    val ready = CompletableDeferred<GatewayMessage>()
    val closed = CompletableDeferred<Unit>()
    var socket: GatewaySocket? = null // guarded by GatewayClient's connection lock
}

internal class EpochFailure(val epoch: Long, message: String, cause: Throwable? = null) :
    GatewayException(message, cause)
