package com.autovoice.business.adapters

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.BusinessResult
import com.autovoice.business.api.DomainAdapter
import com.autovoice.business.api.OperationId
import com.autovoice.business.execution.ActionExecutor
import com.autovoice.business.execution.ActionOutcome
import com.autovoice.business.vehicle.MockVehicleState

/** Vehicle commands: climate and window present separate plugin instances over one vehicle. */
class VehicleDomainAdapter(
    override val domain: String,
    private val operations: Set<OperationId>,
    private val vehicle: MockVehicleState,
    private val executor: ActionExecutor,
    private val onApplied: () -> Unit = {},
) : DomainAdapter {
    override fun claim(intent: com.autovoice.voicecore.Intent): Boolean =
        intent.domain == domain && OperationId.from(intent) in operations

    override fun execute(command: BusinessCommand): BusinessResult {
        val operation = command.operationId ?: return BusinessResult.rejected()
        if (operation !in operations) return BusinessResult.rejected()
        var spoken: String? = null
        val result = executor.execute(command.recordId) {
            spoken = vehicle.apply(command)?.takeIf { it.isNotBlank() }
            spoken != null
        }
        return when (result) {
            ActionOutcome.APPLIED -> {
                onApplied()
                BusinessResult.applied(spoken)
            }
            ActionOutcome.FAILED -> BusinessResult.failed()
            ActionOutcome.DUPLICATE -> BusinessResult(BusinessResult.Status.DUPLICATE)
            ActionOutcome.INVALID_TURN -> BusinessResult.rejected()
        }
    }
}

/** Conversation mode commands emitted by local or cloud semantic results. */
class ConversationDomainAdapter(
    private val executor: ActionExecutor,
    private val onConversationMode: (Boolean) -> Unit = {},
    private val onExitDialogue: () -> Unit = {},
) : DomainAdapter {
    override val domain = "conversation"
    private val operations = setOf(
        OperationId.CONVERSATION_ENTER_CHAT,
        OperationId.CONVERSATION_EXIT_CHAT,
        OperationId.CONVERSATION_EXIT_DIALOGUE,
    )

    override fun claim(intent: com.autovoice.voicecore.Intent): Boolean =
        intent.domain == domain && OperationId.from(intent) in operations

    override fun execute(command: BusinessCommand): BusinessResult {
        val operation = command.operationId ?: return BusinessResult.rejected()
        if (operation !in operations) return BusinessResult.rejected()
        return when (executor.execute(command.recordId) {
            onConversationMode(operation == OperationId.CONVERSATION_ENTER_CHAT)
            if (operation == OperationId.CONVERSATION_EXIT_DIALOGUE) onExitDialogue()
            true
        }) {
            ActionOutcome.APPLIED -> BusinessResult.applied(
                sessionBoundary = operation == OperationId.CONVERSATION_ENTER_CHAT ||
                    operation == OperationId.CONVERSATION_EXIT_DIALOGUE,
            )
            ActionOutcome.FAILED -> BusinessResult.failed()
            ActionOutcome.DUPLICATE -> BusinessResult(BusinessResult.Status.DUPLICATE)
            ActionOutcome.INVALID_TURN -> BusinessResult.rejected()
        }
    }
}

/** Starts a streamed document only after the request has been admitted and claimed once. */
class NewsDomainAdapter(
    private val executor: ActionExecutor,
) : DomainAdapter {
    override val domain = "news"

    override fun claim(intent: com.autovoice.voicecore.Intent): Boolean =
        intent.domain == domain && intent.intent == "read_briefing"

    override fun execute(command: BusinessCommand): BusinessResult {
        if (!claim(command.intent)) return BusinessResult.rejected()
        return when (executor.execute(command.recordId) { command.intent.slots.isEmpty() }) {
            ActionOutcome.APPLIED -> BusinessResult.applied(
                continuation = BusinessResult.Continuation.STREAM_DOCUMENT,
            )
            ActionOutcome.FAILED -> BusinessResult.failed()
            ActionOutcome.DUPLICATE -> BusinessResult(BusinessResult.Status.DUPLICATE)
            ActionOutcome.INVALID_TURN -> BusinessResult.rejected()
        }
    }
}

/** Requests a travel-guide stream once the domain command is adopted. */
class TravelDomainAdapter(
    private val executor: ActionExecutor,
    private val onTravelGuideStarted: (String) -> Unit = {},
) : DomainAdapter {
    override val domain = "travel"

    override fun claim(intent: com.autovoice.voicecore.Intent): Boolean =
        intent.domain == domain && intent.intent == "plan_guide"

    override fun execute(command: BusinessCommand): BusinessResult {
        if (!claim(command.intent)) return BusinessResult.rejected()
        return when (executor.execute(command.recordId) {
            onTravelGuideStarted(command.recordId)
            true
        }) {
            ActionOutcome.APPLIED -> BusinessResult.applied(
                continuation = BusinessResult.Continuation.EXTERNAL_STREAM,
            )
            ActionOutcome.FAILED -> BusinessResult.failed()
            ActionOutcome.DUPLICATE -> BusinessResult(BusinessResult.Status.DUPLICATE)
            ActionOutcome.INVALID_TURN -> BusinessResult.rejected()
        }
    }
}
