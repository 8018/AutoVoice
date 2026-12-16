package com.autovoice.business

import com.autovoice.business.vehicle.MockVehicleState

/** Application business boundary. VoiceEngine only sees [BusinessHandler]. */
class DefaultBusinessHandler(
    private val vehicle: MockVehicleState,
    private val actionGateway: ActionExecutionGateway = ActionExecutionGateway(),
    private val onVehicleApplied: () -> Unit = {},
    private val onConversationMode: (Boolean) -> Unit = {},
    private val onExitDialogue: () -> Unit = {},
    private val onTravelGuideStarted: (String) -> Unit = {},
) : BusinessHandler {
    override fun handle(command: BusinessCommand): BusinessResult {
        val operation = command.operationId ?: return BusinessResult.rejected()
        var appliedText: String? = null
        var onApplied: () -> Unit = {}
        val result = actionGateway.execute(command.turnId) {
            when (operation) {
                OperationId.CLIMATE_APPLY, OperationId.CLIMATE_POWER_ON, OperationId.CLIMATE_POWER_OFF,
                OperationId.CLIMATE_SET_TEMPERATURE, OperationId.WINDOW_POWER_ON,
                OperationId.WINDOW_POWER_OFF -> {
                    appliedText = vehicle.apply(command)
                    onApplied = onVehicleApplied
                    appliedText != null
                }
                OperationId.CONVERSATION_ENTER_CHAT, OperationId.CONVERSATION_EXIT_CHAT,
                OperationId.CONVERSATION_EXIT_DIALOGUE -> {
                    onApplied = {
                        onConversationMode(operation == OperationId.CONVERSATION_ENTER_CHAT)
                        if (operation == OperationId.CONVERSATION_EXIT_DIALOGUE) onExitDialogue()
                    }
                    true
                }
                OperationId.NEWS_READ_BRIEFING -> command.intent.slots.isEmpty()
                OperationId.TRAVEL_PLAN_GUIDE -> {
                    onApplied = { onTravelGuideStarted(command.turnId) }
                    true
                }
            }
        }
        return when (result) {
            ActionExecutionGateway.Result.APPLIED -> {
                onApplied()
                BusinessResult.applied(appliedText)
            }
            ActionExecutionGateway.Result.FAILED -> BusinessResult.failed()
            ActionExecutionGateway.Result.DUPLICATE -> BusinessResult(BusinessResult.Status.DUPLICATE)
            ActionExecutionGateway.Result.INVALID_TURN -> BusinessResult.rejected()
        }
    }
}
