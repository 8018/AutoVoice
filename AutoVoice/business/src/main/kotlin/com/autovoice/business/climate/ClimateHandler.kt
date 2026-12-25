package com.autovoice.business.climate

import com.autovoice.business.api.BusinessCommand
import com.autovoice.business.vehicle.toDigitsString
import com.autovoice.voicecore.SlotValue
import com.google.gson.JsonObject
import com.google.gson.GsonBuilder
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.reflect.TypeToken

data class ClimateState(
    val power: Boolean = false,
    val driver: Double = 24.0,
    val passenger: Double = driver,
    val sync: Boolean = true,
    val fan: Int = 3,
    val mode: String = "auto",
    val circulation: String = "outside",
    val airflow: String = "face",
    val frontDefrost: Boolean = false,
    val rearDefrost: Boolean = false,
    val lastCommand: String = "",
    val feedback: String = "",
) {
    companion object {
        val modes = mapOf("auto" to "自动", "cool" to "制冷", "heat" to "制热", "vent" to "送风")
        val directions = mapOf("face" to "吹脸", "feet" to "吹脚", "glass" to "吹窗",
            "face_feet" to "吹脸吹脚", "feet_glass" to "吹脚吹窗", "face_glass" to "吹脸吹窗",
            "face_feet_glass" to "吹脸吹脚吹窗")
    }

    fun describe(field: String, zone: String? = null): String = when (field) {
        "power" -> "空调" + power.status()
        "temperature" -> when (zone) {
            "passenger" -> "副驾${passenger.toDigitsString()}度"
            "driver" -> "主驾${driver.toDigitsString()}度"
            else -> if (sync) "空调温度${driver.toDigitsString()}度"
                else describe(field, "driver") + "，" + describe(field, "passenger")
        }
        "fan" -> "风量${fan}档"
        "mode" -> "${modes.getValue(mode)}模式"
        "circulation" -> if (circulation == "inside") "内循环" else "外循环"
        "airflow" -> directions.getValue(airflow)
        "front_defrost" -> "前挡除雾" + frontDefrost.status()
        "rear_defrost" -> "后挡除雾" + rearDefrost.status()
        "sync" -> "双区同步" + sync.status()
        "status" -> listOf("power", "temperature", "fan", "mode", "circulation", "airflow",
            "sync", "front_defrost", "rear_defrost").joinToString("，") { describe(it, zone) }
        else -> error("Unknown climate field")
    }

    private fun Boolean.status() = if (this) "已开启" else "已关闭"
}

internal class ClimateHandler(initialPower: Boolean, initialTemperature: Double) {
    private val parser = GsonBuilder().setStrictness(Strictness.STRICT).create()
    private val stepsType = object : TypeToken<List<Map<String, JsonPrimitive>>>() {}
    @Volatile var state = ClimateState(initialPower, initialTemperature)
        private set

    @Synchronized fun power(on: Boolean): String {
        val text = if (on) "已为您打开空调" else "已为您关闭空调"
        state = state.copy(power = on, lastCommand = if (on) "打开空调" else "关闭空调", feedback = text)
        return text
    }

    @Synchronized fun setTarget(command: BusinessCommand): String? {
        if (command.intent.schemaVersion != "1.0") return null
        val target = command.intent.slots["temperature"] as? SlotValue.Number ?: return null
        if (target.v !in 16.0..32.0 || (target.unit != null && target.unit != "celsius")) return null
        if ("zone" in command.intent.slots) {
            val zone = command.intent.slots["zone"] as? SlotValue.EnumValue ?: return null
            if (command.intent.slots.size != 2 || zone.unit != null || target.unit != "celsius" ||
                target.v % 1.0 != 0.0 || zone.v !in setOf("driver", "passenger", "both")) return null
            val step = JsonObject().apply {
                addProperty("op", "temperature")
                addProperty("value", target.v.toInt())
                addProperty("zone", zone.v)
            }
            return apply("[$step]", "语音")
        }
        if (command.intent.slots.size != 1) return null
        val text = "已为您把空调调到${target.v.toDigitsString()}度"
        state = state.copy(driver = target.v, passenger = if (state.sync) target.v else state.passenger,
            lastCommand = "设置温度", feedback = text)
        return text
    }

    // Compute on a snapshot. A malformed later step must never leave a partial change.
    @Synchronized fun apply(actions: String, source: String): String? {
        if (actions.length > 2048) return null
        return try {
            // Map decoding rejects duplicate names, including two conflicting zone fields.
            val steps = parser.fromJson(actions, stepsType)
            require(steps.size in 1..8)
            var next = state
            val commands = mutableListOf<String>()
            val replies = mutableListOf<String>()
            for (step in steps) {
                val action = JsonObject().also { obj -> step.forEach { (key, value) -> obj.add(key, value) } }
                val op = action.getAsJsonPrimitive("op").asString
                val zone = action.get("zone")?.asString
                require(action.size() == if (zone == null) 2 else 3)
                if (zone != null) {
                    require(zone in setOf("driver", "passenger", "both"))
                    require(op in setOf("temperature", "adjust_temperature", "query"))
                }
                val value = action.getAsJsonPrimitive("value")
                next = next.transition(op, action, zone)
                val field = if (op == "query") value.asString else op.removePrefix("adjust_")
                val reply = next.describe(field, zone)
                replies += reply
                commands += when (op) {
                    "query" -> "查询" + reply.substringBefore("已").take(2)
                    "adjust_temperature" -> "温度调整${value.asInt}度"
                    "adjust_fan" -> "风量调整${value.asInt}档"
                    else -> reply.replace("已开启", "开启").replace("已关闭", "关闭")
                }
            }
            val text = replies.joinToString("，")
            state = next.copy(lastCommand = source + " · " + commands.joinToString("、"), feedback = text)
            text
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun ClimateState.transition(op: String, action: JsonObject, zone: String?): ClimateState {
        val v = action.getAsJsonPrimitive("value")
        fun number(range: IntRange): Int {
            require(v.isNumber)
            return v.asString.toInt().also { require(it in range && it != 0) }
        }
        fun switch(): Boolean {
            require(v.isString && v.asString in setOf("on", "off"))
            return v.asString == "on"
        }
        return when (op) {
            "power" -> copy(power = switch())
            "sync" -> copy(sync = switch(), passenger = if (switch()) driver else passenger)
            "temperature", "adjust_temperature" -> {
                val both = zone == "both" || (zone == null && sync)
                val current = if (zone == "passenger") passenger else driver
                val target = if (op == "temperature") number(16..32).toDouble()
                    else (current + number(-16..16)).coerceIn(16.0, 32.0)
                copy(driver = if (zone == "passenger") driver else target,
                    passenger = if (both || zone == "passenger") target else passenger, sync = both)
            }
            "fan" -> copy(fan = number(1..7))
            "adjust_fan" -> copy(fan = (fan + number(-6..6)).coerceIn(1, 7))
            "mode" -> copy(mode = v.asString.also { require(it in ClimateState.modes) })
            "airflow" -> copy(airflow = v.asString.also { require(it in ClimateState.directions) })
            "circulation" -> copy(circulation = v.asString.also { require(it in setOf("inside", "outside")) })
            "front_defrost" -> copy(frontDefrost = switch())
            "rear_defrost" -> copy(rearDefrost = switch())
            "query" -> this
            else -> error("Unknown climate operation")
        }
    }
}
