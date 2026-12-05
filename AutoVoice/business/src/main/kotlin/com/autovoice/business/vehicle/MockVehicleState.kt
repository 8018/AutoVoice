package com.autovoice.business.vehicle

import com.autovoice.business.BusinessCommand
import com.autovoice.business.OperationId
import com.autovoice.business.climate.ClimateHandler
import com.autovoice.business.window.WindowHandler
import com.autovoice.voicecore.Intent

/** Shared simulated vehicle used for command execution and UI snapshots. */
class MockVehicleState(
    acOn: Boolean = false,
    acTemperatureC: Double = 24.0,
    windowsOpen: Boolean = false,
) {
    private val climate = ClimateHandler(acOn, acTemperatureC)
    private val window = WindowHandler(windowsOpen)

    val isAcOn: Boolean get() = climate.isOn
    val acTemperature: Double get() = climate.temperature
    val isWindowsOpen: Boolean get() = window.isOpen

    fun apply(command: BusinessCommand): String? = when (command.operationId) {
        OperationId.CLIMATE_POWER_ON -> climate.power(true)
        OperationId.CLIMATE_POWER_OFF -> climate.power(false)
        OperationId.CLIMATE_SET_TEMPERATURE -> climate.setTarget(command)
        OperationId.WINDOW_POWER_ON -> window.power(true)
        OperationId.WINDOW_POWER_OFF -> window.power(false)
        else -> null
    }

    fun apply(intent: Intent): String? = apply(BusinessCommand(turnId = "", intent = intent))
}
