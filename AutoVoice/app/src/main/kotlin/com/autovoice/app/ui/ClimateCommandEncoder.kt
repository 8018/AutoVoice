package com.autovoice.app.ui

import com.google.gson.JsonObject

internal sealed interface ClimateAction {
    data class DriverTemperature(val delta: Int, val sync: Boolean) : ClimateAction
    data class PassengerTemperature(val delta: Int) : ClimateAction
    data class Fan(val delta: Int) : ClimateAction
    data class Toggle(val op: String, val current: Boolean) : ClimateAction
    data class Option(val op: String, val key: String) : ClimateAction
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
        when (action) {
            is ClimateAction.DriverTemperature ->
                adjust("adjust_temperature", action.delta, if (action.sync) "both" else "driver")
            is ClimateAction.PassengerTemperature -> adjust("adjust_temperature", action.delta, "passenger")
            is ClimateAction.Fan -> adjust("adjust_fan", action.delta)
            is ClimateAction.Toggle -> select(action.op, if (action.current) "off" else "on")
            is ClimateAction.Option -> select(action.op, action.key)
            is ClimateAction.Airflow -> {
                val (directions, key) = action
                val active = if (key in directions) directions - key else directions + key
                select("airflow", listOf("face", "feet", "glass").filter { it in active }.joinToString("_"))
            }
        }
        return "[$step]"
    }
}
