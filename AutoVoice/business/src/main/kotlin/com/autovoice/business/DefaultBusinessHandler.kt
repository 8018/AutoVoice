package com.autovoice.business
import com.autovoice.business.api.*

import com.autovoice.business.adapters.ConversationDomainAdapter
import com.autovoice.business.adapters.NewsDomainAdapter
import com.autovoice.business.adapters.TravelDomainAdapter
import com.autovoice.business.adapters.VehicleDomainAdapter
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
    private val registry = DomainAdapterRegistry(listOf(
        VehicleDomainAdapter(
            "climate",
            setOf(
                OperationId.CLIMATE_APPLY,
                OperationId.CLIMATE_POWER_ON,
                OperationId.CLIMATE_POWER_OFF,
                OperationId.CLIMATE_SET_TEMPERATURE,
            ),
            vehicle, actionGateway, onVehicleApplied,
        ),
        VehicleDomainAdapter(
            "window",
            setOf(OperationId.WINDOW_POWER_ON, OperationId.WINDOW_POWER_OFF),
            vehicle, actionGateway, onVehicleApplied,
        ),
        ConversationDomainAdapter(actionGateway, onConversationMode, onExitDialogue),
        NewsDomainAdapter(actionGateway),
        TravelDomainAdapter(actionGateway, onTravelGuideStarted),
    ))

    override fun handle(command: BusinessCommand): BusinessResult = registry.handle(command)
}
