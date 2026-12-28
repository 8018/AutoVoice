package com.autovoice.common

import com.autovoice.common.api.TurnRetired
import com.autovoice.common.api.TurnWaitOwner
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.gatewayclient.GatewayException
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.autovoice.voicecore.session.CloudUnavailableException
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException

/** One explicit text request over the shared gateway. It owns no audio or ASR lifecycle. */
class GatewayBusinessTextChannel(
    private val client: GatewayClient,
    private val bridge: GatewayBridge,
    private val protocol: GatewayProtocolSender,
    private val ensureReady: suspend () -> Unit,
    private val sessionId: () -> String,
    private val onTransportFailure: (Throwable) -> Unit,
    private val lease: GatewayConnectionOwner.Lease? = null,
) {
    suspend fun run(requestId: String, text: String, language: String = "zh-CN", utteranceId: String = requestId): Reply {
        require(utteranceId.isNotBlank() && requestId.isNotBlank() && text.isNotBlank())
        val segmentId = "text-${UUID.randomUUID()}"
        val wait = bridge.waits.open(segmentId, utteranceId, requestId, coroutineContext[TurnWaitOwner], lease = lease)
        var sent = false
        try {
            return wait.execute {
                val proposal = protocol.capture(utteranceId)
                ensureReady()
                bridge.bind(wait)
                if (!client.supportsCapability(GatewayProtocolSender.TEXT_RECOGNITION_CAPABILITY)) {
                    throw CloudRequestFailedException("UNSUPPORTED_CAPABILITY: server does not accept text")
                }
                protocol.textRequest(sessionId(), requestId, utteranceId, segmentId, text, language,
                    proposal, wait.activeEpoch())
                sent = true
            }
        } catch (retired: TurnRetired) {
            throw retired
        } catch (cancelled: CancellationException) {
            if (wait.fail(cancelled) && sent) {
                runCatching { protocol.cancelTurn(segmentId, "text_request_discarded", requireNotNull(wait.epoch)) }
            }
            throw cancelled
        } catch (error: GatewayRemoteException) {
            if (error.code == "CONNECTION_FAILED" || error.code == "CONNECTION_CLOSED") {
                onTransportFailure(error)
                throw CloudUnavailableException("text connection lost; request will not be replayed", error)
            }
            throw CloudRequestFailedException("text request rejected (${error.code}): ${error.message}", error)
        } catch (error: GatewayException) {
            onTransportFailure(error)
            throw CloudUnavailableException("text connection lost; request will not be replayed", error)
        }
    }
}
