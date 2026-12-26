package com.autovoice.business.climate

import com.google.gson.JsonObject

sealed interface ClimateAction {
    data class DriverTemperature(val delta: Int, val sync: Boolean) : ClimateAction
    data class PassengerTemperature(val delta: Int) : ClimateAction
    data class Fan(val delta: Int) : ClimateAction
    data class Power(val enabled: Boolean) : ClimateAction
    data class Sync(val enabled: Boolean) : ClimateAction
    data class FrontDefrost(val enabled: Boolean) : ClimateAction
    data class RearDefrost(val enabled: Boolean) : ClimateAction
    data class Mode(val key: String) : ClimateAction
    data class Circulation(val key: String) : ClimateAction
    data class Airflow(val directions: List<String>, val key: String) : ClimateAction
}

internal object ClimateCommandEncoder {
    fun encode(action: ClimateAction): String {
        val step = JsonObject()
        fun adjust(op: String, delta: Int, zone: String? = null) {
            step.addProperty("op", op)
            step.addProperty("value", delta)
            if (zone != null) step.addProperty("zone", zone)
        }
        fun select(op: String, value: String) {
            step.addProperty("op", op)
            step.addProperty("value", value)
        }
        fun toggle(op: String, enabled: Boolean) = select(op, if (enabled) "on" else "off")
        when (action) {
            is ClimateAction.DriverTemperature ->
                adjust("adjust_temperature", action.delta, if (action.sync) "both" else "driver")
            is ClimateAction.PassengerTemperature -> adjust("adjust_temperature", action.delta, "passenger")
            is ClimateAction.Fan -> adjust("adjust_fan", action.delta)
            is ClimateAction.Power -> toggle("power", action.enabled)
            is ClimateAction.Sync -> toggle("sync", action.enabled)
            is ClimateAction.FrontDefrost -> toggle("front_defrost", action.enabled)
            is ClimateAction.RearDefrost -> toggle("rear_defrost", action.enabled)
            is ClimateAction.Mode -> select("mode", action.key)
            is ClimateAction.Circulation -> select("circulation", action.key)
            is ClimateAction.Airflow -> {
                val (directions, key) = action
                val active = if (key in directions) directions - key else directions + key
                select("airflow", listOf("face", "feet", "glass").filter { it in active }.joinToString("_"))
            }
        }
        return "[$step]"
    }
}
