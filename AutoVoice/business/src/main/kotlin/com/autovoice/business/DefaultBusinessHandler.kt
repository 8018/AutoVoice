package com.autovoice.business
import com.autovoice.business.api.*

import com.autovoice.business.adapters.ConversationDomainAdapter
import com.autovoice.business.adapters.NewsDomainAdapter
import com.autovoice.business.adapters.TravelDomainAdapter
import com.autovoice.business.adapters.VehicleDomainAdapter
import com.autovoice.business.execution.ActionExecutor
import com.autovoice.business.execution.ActionOutcome
import com.autovoice.business.vehicle.MockVehicleState

/**
 * Backwards-compatible composition root for the built-in business plugins. The selection logic
 * lives in [DomainAdapterRegistry], not in a growing `when (OperationId)` in this class.
 */
class DefaultBusinessHandler(
    vehicle: MockVehicleState,
    actionGateway: ActionExecutionGateway = ActionExecutionGateway(),
    onVehicleApplied: () -> Unit = {},
    onConversationMode: (Boolean) -> Unit = {},
    onExitDialogue: () -> Unit = {},
    onTravelGuideStarted: (String) -> Unit = {},
) : BusinessHandler {
    private val executor = ActionExecutor { recordId, action ->
        when (actionGateway.execute(recordId, action)) {
            ActionExecutionGateway.Result.APPLIED -> ActionOutcome.APPLIED
            ActionExecutionGateway.Result.FAILED -> ActionOutcome.FAILED
            ActionExecutionGateway.Result.DUPLICATE -> ActionOutcome.DUPLICATE
            ActionExecutionGateway.Result.INVALID_TURN -> ActionOutcome.INVALID_TURN
        }
    }

    private val registry = DomainAdapterRegistry(listOf(
        VehicleDomainAdapter(
            "climate",
            setOf(
                OperationId.CLIMATE_APPLY,
                OperationId.CLIMATE_POWER_ON,
                OperationId.CLIMATE_POWER_OFF,
                OperationId.CLIMATE_SET_TEMPERATURE,
            ),
            vehicle, executor, onVehicleApplied,
        ),
        VehicleDomainAdapter(
            "window",
            setOf(OperationId.WINDOW_POWER_ON, OperationId.WINDOW_POWER_OFF),
            vehicle, executor, onVehicleApplied,
        ),
        ConversationDomainAdapter(executor, onConversationMode, onExitDialogue),
        NewsDomainAdapter(executor),
        TravelDomainAdapter(executor, onTravelGuideStarted),
    ))

    override fun handle(command: BusinessCommand): BusinessResult = registry.handle(command)
}
