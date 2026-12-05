package com.autovoice.business.climate

import com.autovoice.business.BusinessCommand
import com.autovoice.business.vehicle.toDigitsString
import com.autovoice.voicecore.SlotValue

internal class ClimateHandler(initialPower: Boolean, initialTemperature: Double) {
    var isOn = initialPower
        private set
    var temperature = initialTemperature
        private set

    fun power(on: Boolean): String {
        isOn = on
        return if (on) "已为您打开空调" else "已为您关闭空调"
    }

    fun setTarget(command: BusinessCommand): String? {
        val target = command.intent.slots["temperature"] as? SlotValue.Number ?: return null
        temperature = target.v
        return "已为您把空调调到${temperature.toDigitsString()}度"
    }
}
