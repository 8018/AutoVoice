package com.autovoice.business.api

import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.GatewayMessage

/** Input identity is frozen before recognition, while only a semantic winner may be adopted. */
interface AdoptedInputHandler {
    fun capture(turnId: String, text: String? = null)
    fun transcript(turnId: String, text: String)
    fun adopt(turn: AdoptedTurn): String?
    fun reply(turnId: String, text: String) {}
    fun resetMemory() {}
    /** Revoke outstanding questions and authorizations without stopping active business operations. */
    fun endInteraction() = resetMemory()
}

data class AdoptedTurn(
    val turnId: String,
    val text: String,
    val intent: Intent? = null,
    val proposal: GatewayMessage? = null,
    val cloud: Boolean = true,
    /** Claim the reply during adoption. Deliver the final text once, or empty text on cancellation. */
    val deferReply: (() -> (String) -> Unit)? = null,
)

/**
 * Boundary between the voice pipeline and product business capabilities.
 *
 * The caller has already completed turn validation and arbitration. Implementations own domain
 * routing and side effects; the voice engine never needs to know about navigation, climate, or a
 * concrete vehicle state.
 */
fun interface BusinessHandler {
    fun handle(command: BusinessCommand): BusinessResult
}

data class BusinessCommand(
    val recordId: String,
    val intent: Intent,
) {
    val operationId: OperationId? = OperationId.from(intent)
}

data class BusinessResult(
    val status: Status,
    val speakText: String? = null,
    val continuation: Continuation = Continuation.SPEAK,
    /** The applied operation deliberately reset its own dialogue/session while executing. */
    val sessionBoundary: Boolean = false,
) {
    enum class Status { APPLIED, FAILED, DUPLICATE, REJECTED }
    enum class Continuation { SPEAK, STREAM_DOCUMENT, EXTERNAL_STREAM }

    companion object {
        fun applied(
            speakText: String? = null,
            continuation: Continuation = Continuation.SPEAK,
            sessionBoundary: Boolean = false,
        ) = BusinessResult(Status.APPLIED, speakText, continuation, sessionBoundary)
        fun failed() = BusinessResult(Status.FAILED)
        fun rejected() = BusinessResult(Status.REJECTED)
    }
}

/** Domain registry used by the application composition root. */
class BusinessRouter(
    handlers: Map<String, BusinessHandler>,
    private val fallback: BusinessHandler = BusinessHandler { BusinessResult.rejected() },
) : BusinessHandler {
    private val handlers = handlers.toMap()

    override fun handle(command: BusinessCommand): BusinessResult =
        handlers[command.intent.domain]?.handle(command) ?: fallback.handle(command)
}
