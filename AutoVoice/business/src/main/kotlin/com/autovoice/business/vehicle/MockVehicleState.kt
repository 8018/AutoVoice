package com.autovoice.business.vehicle

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.api.OperationId
import com.autovoice.business.climate.ClimateAction
import com.autovoice.business.climate.ClimateCommandEncoder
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

    val climateState get() = climate.state

    fun controlClimate(action: ClimateAction) = controlClimate(ClimateCommandEncoder.encode(action))

    internal fun controlClimate(actions: String) = climate.apply(actions, "面板")

    val isAcOn: Boolean get() = climate.state.power
    val acTemperature: Double get() = climate.state.driver
    val isWindowsOpen: Boolean get() = window.isOpen

    fun apply(command: BusinessCommand): String? = when (command.operationId) {
        OperationId.CLIMATE_APPLY -> (command.intent.slots["actions"] as? com.autovoice.voicecore.SlotValue.StringValue)
            ?.takeIf { it.unit == null }?.v
            ?.takeIf { command.intent.schemaVersion == "1.0" && command.intent.slots.size == 1 }
            ?.let { climate.apply(it, "语音") }
        OperationId.CLIMATE_POWER_ON -> climate.power(true)
        OperationId.CLIMATE_POWER_OFF -> climate.power(false)
        OperationId.CLIMATE_SET_TEMPERATURE -> climate.setTarget(command)
        OperationId.WINDOW_POWER_ON -> window.power(true)
        OperationId.WINDOW_POWER_OFF -> window.power(false)
        else -> null
    }

    fun apply(intent: Intent): String? = apply(BusinessCommand(recordId = "", intent = intent))
}
