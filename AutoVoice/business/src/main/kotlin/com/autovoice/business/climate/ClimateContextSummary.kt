package com.autovoice.business.climate

import com.autovoice.business.api.BusinessContextProvider
import com.autovoice.business.api.DomainSummary

/** Produces the climate domain context summary for cloud NLU turns. */
object ClimateContextSummary {
    fun provider(snapshot: () -> ClimateState): BusinessContextProvider = BusinessContextProvider {
        val state = snapshot()
        if (state.power) {
            DomainSummary(
                "climate",
                mapOf(
                    "power" to "on",
                    "driverCelsius" to state.driver.toString(),
                ),
            )
        } else {
            null
        }
    }
}
