package com.autovoice.business

import com.autovoice.business.api.DomainSummary
import com.autovoice.business.climate.ClimateContextSummary
import com.autovoice.business.climate.ClimateState
import com.autovoice.business.vehicle.MockVehicleState
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ClimateTest {
    @Test fun summaryUsesOneFreshSnapshot() {
        var reads = 0
        var state = ClimateState()
        val context = ClimateContextSummary.provider { reads++; state }
        assertNull(context.snapshot("off"))
        assertEquals(1, reads)
        for (driver in listOf(22.5, 24.0)) {
            state = ClimateState(power = true, driver = driver, passenger = 25.0, sync = false)
            assertEquals(DomainSummary("climate", mapOf("power" to "on", "driverCelsius" to driver.toString())),
                context.snapshot("on-$driver"))
        }
        assertEquals(3, reads)
    }

    private val car by lazy { MockVehicleState() }

    @Test fun legacyZonedTemperaturePreservesScopeAndRejectsLossyConversions() {
        val vehicle = MockVehicleState(acTemperatureC = 21.0)
        fun legacy(value: Double, unit: String, zone: String) = Intent("1.0", "climate", "set_temperature",
            mapOf("temperature" to SlotValue.Number(value, unit), "zone" to SlotValue.EnumValue(zone)),
            0.95, "nlu.iflytek.api")
        val before = vehicle.climateState
        assertNull(vehicle.apply(legacy(24.5, "celsius", "driver")))
        assertNull(vehicle.apply(legacy(24.0, "fahrenheit", "driver")))
        assertNull(vehicle.apply(legacy(24.0, "celsius", "rear")))
        assertNull(vehicle.controlClimate("""[{"op":"temperature","zone":"driver","zone":"both","value":24}]"""))
        assertEquals(before, vehicle.climateState)
        assertNotNull(vehicle.apply(legacy(24.0, "celsius", "driver")))
        assertEquals(24.0, vehicle.climateState.driver)
        assertEquals(21.0, vehicle.climateState.passenger)
        assertFalse(vehicle.climateState.sync)
    }

    @Test fun driverOnlyCandidatePreservesPassengerEvenWhenInitiallySynced() {
        val vehicle = MockVehicleState(acTemperatureC = 21.0)
        assertTrue(vehicle.climateState.sync)
        val candidate = JsonParser.parseReader(javaClass.getResourceAsStream("/nlu-driver.json")!!.reader())
        val intent = candidate.asJsonObject["result"].asJsonObject["intent"].asJsonObject
        val actions = intent["slots"].asJsonObject["actions"].asJsonObject["value"].asString
        assertNotNull(vehicle.apply(Intent(intent["schemaVersion"].asString, intent["domain"].asString,
            intent["intent"].asString, mapOf("actions" to SlotValue.StringValue(actions)),
            intent["confidence"].asDouble, intent["source"].asString)))
        assertEquals(24.0, vehicle.climateState.driver)
        assertEquals(21.0, vehicle.climateState.passenger)
        assertFalse(vehicle.climateState.sync)
    }

    @Test fun sharedWireAndAtomicUpdates() {
        val fixture = JsonParser.parseReader(javaClass.getResourceAsStream("/climate-apply.json")!!.reader()).asJsonObject
        val actions = fixture["slots"].asJsonObject["actions"].asJsonObject["value"].asString
        val intent = Intent(fixture["schemaVersion"].asString, fixture["domain"].asString, fixture["intent"].asString,
            mapOf("actions" to SlotValue.StringValue(actions)), fixture["confidence"].asDouble, "rexuninlu")
        assertNotNull(car.apply(intent))
        assertTrue(car.isAcOn)
        assertEquals(23.0, car.acTemperature)
        assertEquals(3, car.climateState.fan)
        val before = car.climateState
        assertNull(car.controlClimate("""[{"op":"power","value":"off"},{"op":"fan","value":8}]"""))
        assertEquals(before, car.climateState)
    }

    @Test fun zonesLimitsAndQuery() {
        car.controlClimate("""[{"op":"temperature","zone":"passenger","value":31},{"op":"adjust_temperature","zone":"passenger","value":2}]""")
        assertEquals(32.0, car.climateState.passenger)
        assertEquals(24.0, car.climateState.driver)
        assertFalse(car.climateState.sync)
        assertEquals("副驾32度", car.controlClimate("""[{"op":"query","value":"temperature","zone":"passenger"}]"""))
        car.controlClimate("""[{"op":"sync","value":"on"},{"op":"adjust_fan","value":-5}]""")
        assertEquals(24.0, car.climateState.passenger)
        assertEquals(1, car.climateState.fan)
    }

    @Test fun modeAirflowAndDefrost() {
        assertNotNull(car.controlClimate("""[{"op":"mode","value":"cool"},{"op":"airflow","value":"feet_glass"},
            {"op":"circulation","value":"inside"},{"op":"front_defrost","value":"on"},{"op":"rear_defrost","value":"on"}]"""))
        val state = car.climateState
        assertEquals("cool", state.mode)
        assertEquals("feet_glass", state.airflow)
        assertEquals("inside", state.circulation)
        assertTrue(state.frontDefrost && state.rearDefrost)
    }
}
