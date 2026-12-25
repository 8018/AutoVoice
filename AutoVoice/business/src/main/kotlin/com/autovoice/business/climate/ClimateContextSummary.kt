package com.autovoice.business.climate

import com.autovoice.business.api.BusinessContextProvider
import com.autovoice.business.api.DomainSummary
import com.autovoice.business.vehicle.MockVehicleState

/** Produces the climate domain context summary for cloud NLU turns. */
object ClimateContextSummary {
    fun provider(vehicle: MockVehicleState): BusinessContextProvider = BusinessContextProvider {
        if (vehicle.isAcOn) {
            DomainSummary(
                "climate",
                mapOf(
                    "power" to "on",
                    "driverCelsius" to vehicle.acTemperature.toString(),
                ),
            )
        } else {
            null
        }
    }
}
