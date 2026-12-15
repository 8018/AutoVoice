package com.autovoice.business

import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.voicebusiness.navigation.NavigationExecutor

/** Application business boundary. VoiceEngine only sees [BusinessHandler]. */
class DefaultBusinessHandler(
    private val vehicle: MockVehicleState,
    private val navigation: NavigationExecutor?,
    private val actionGateway: ActionExecutionGateway = ActionExecutionGateway(),
    private val onVehicleApplied: () -> Unit = {},
    private val onConversationMode: (Boolean) -> Unit = {},
    private val onExitDialogue: () -> Unit = {},
    private val onTravelGuideStarted: (String) -> Unit = {},
) : BusinessHandler {
    override fun handle(command: BusinessCommand): BusinessResult {
        var appliedText: String? = null
        var onApplied: () -> Unit = {}
        val result = actionGateway.execute(command.turnId) {
            when (command.operationId) {
                OperationId.CLIMATE_APPLY, OperationId.CLIMATE_POWER_ON, OperationId.CLIMATE_POWER_OFF,
                OperationId.CLIMATE_SET_TEMPERATURE, OperationId.WINDOW_POWER_ON,
                OperationId.WINDOW_POWER_OFF -> {
                    appliedText = vehicle.apply(command)
                    if (appliedText != null) navigation?.abortPendingTask()
                    onApplied = onVehicleApplied
                    appliedText != null
                }
                OperationId.NAVIGATION_STOP -> {
                    if (command.intent.slots.isNotEmpty()) false else {
                        appliedText = navigation?.stopGuidance()
                        appliedText != null
                    }
                }
                OperationId.NAVIGATION_DRAFT, OperationId.NAVIGATION_PREVIEW,
                OperationId.NAVIGATION_NAVIGATE, OperationId.NAVIGATION_PLAN_ROUTE,
                OperationId.NAVIGATION_SELECT, OperationId.NAVIGATION_CHOOSE_DESTINATION,
                OperationId.NAVIGATION_CANCEL -> {
                    val action = navigation?.executeWithResult(command.intent, command.turnId)
                    if (action?.accepted == true && action.status == com.autovoice.voicebusiness.navigation.NavigationActionStatus.PENDING) appliedText = action.userFeedback
                    action?.accepted == true
                }
                OperationId.CONVERSATION_ENTER_CHAT, OperationId.CONVERSATION_EXIT_CHAT,
                OperationId.CONVERSATION_EXIT_DIALOGUE -> {
                    navigation?.abortPendingTask()
                    onApplied = {
                        onConversationMode(command.operationId == OperationId.CONVERSATION_ENTER_CHAT)
                        if (command.operationId == OperationId.CONVERSATION_EXIT_DIALOGUE) onExitDialogue()
                    }
                    true
                }
                OperationId.NEWS_READ_BRIEFING -> command.intent.slots.isEmpty()
                OperationId.TRAVEL_PLAN_GUIDE -> {
                    onApplied = { onTravelGuideStarted(command.turnId) }
                    true
                }
                null -> {
                    if (command.intent.domain != NavigationExecutor.DOMAIN_NAVIGATION) navigation?.abortPendingTask()
                    false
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
