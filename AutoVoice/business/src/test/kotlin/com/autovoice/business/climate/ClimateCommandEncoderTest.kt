package com.autovoice.business.climate

import com.autovoice.business.climate.ClimateAction.*
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ClimateCommandEncoderTest {
    private fun step(action: ClimateAction) =
        JsonParser.parseString(ClimateCommandEncoder.encode(action)).asJsonArray.single().asJsonObject

    @Test fun numericAdjustmentsKeepZoneAndSign() {
        val synced = step(DriverTemperature(-1, sync = true))
        assertEquals("adjust_temperature", synced["op"].asString)
        assertTrue(synced["value"].asJsonPrimitive.isNumber)
        assertEquals(-1, synced["value"].asInt)
        assertEquals("both", synced["zone"].asString)
        assertEquals("driver", step(DriverTemperature(1, sync = false))["zone"].asString)
        assertEquals("passenger", step(PassengerTemperature(1))["zone"].asString)
        val fan = step(Fan(1))
        assertFalse(fan.has("zone"))
        assertTrue(fan["value"].asJsonPrimitive.isNumber)
        assertEquals("adjust_fan", fan["op"].asString)
    }

    @Test fun airflowFollowsProtocolOrderRegardlessOfSelectionOrder() {
        assertEquals("face_feet_glass", step(Airflow(listOf("feet", "glass"), "face"))["value"].asString)
        assertEquals("face_glass", step(Airflow(listOf("face", "feet", "glass"), "feet"))["value"].asString)
    }

    @Test fun switchesAndOptionsMapToTheirOwnOperation() {
        fun check(action: ClimateAction, operation: String, value: String) {
            val result = step(action)
            assertEquals(operation, result["op"].asString)
            assertEquals(value, result["value"].asString)
        }
        check(Sync(false), "sync", "off")
        check(Power(true), "power", "on")
        check(FrontDefrost(true), "front_defrost", "on")
        check(RearDefrost(false), "rear_defrost", "off")
        check(Mode("cool"), "mode", "cool")
        check(Circulation("inside"), "circulation", "inside")
    }
}
