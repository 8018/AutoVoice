package com.autovoice.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.business.vehicle.MockVehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w480dp-h900dp")
class ClimatePanelTest {
    @get:Rule val compose = createComposeRule()

    private fun show(vehicle: MockVehicleState) {
        var state by mutableStateOf(vehicle.climateState)
        compose.setContent {
            ClimatePanel(state) {
                checkNotNull(vehicle.controlClimate(it)) { "Invalid panel command: $it" }
                state = vehicle.climateState
            }
        }
        compose.onNodeWithText("展开控制").performClick()
    }

    private fun step(zone: String, button: String) =
        compose.onNode(hasText(button) and hasAnySibling(hasText(zone)))

    @Test fun driverAdjustsBothZonesUntilPassengerOverridesThenSyncRestoresDriverTemperature() {
        val vehicle = MockVehicleState(acTemperatureC = 31.0)
        show(vehicle)
        step("主驾", "+").performClick()
        step("主驾", "+").assertIsNotEnabled()
        step("副驾", "+").assertIsNotEnabled()
        compose.onAllNodesWithText("32 °C").assertCountEquals(2)

        step("副驾", "−").performClick()
        compose.onNodeWithText("双区同步").assertIsNotSelected()
        step("主驾", "−").performClick().performClick()
        compose.waitForIdle()
        assertEquals(30.0, vehicle.climateState.driver, 0.0)
        assertEquals(31.0, vehicle.climateState.passenger, 0.0)
        compose.onNodeWithText("双区同步").performClick().assertIsSelected()
        compose.onAllNodesWithText("30 °C").assertCountEquals(2)
    }

    @Test fun lastAirflowDirectionCannotBeRemovedAndMultipleSelectionsReachTheVehicle() {
        val vehicle = MockVehicleState()
        show(vehicle)
        val face = compose.onNodeWithText("吹脸")
        val feet = compose.onNode(hasText("吹脚") and hasClickAction())
        face.assertIsNotEnabled()
        feet.performClick()
        face.assertIsEnabled().performClick()
        feet.assertIsNotEnabled()
        compose.onNodeWithText("吹窗").performClick()
        compose.onNodeWithText("吹脚吹窗").assertExists()
        assertEquals("feet_glass", vehicle.climateState.airflow)
    }

    @Test fun powerFanAndDefrostControlsUpdateVehicleAndSummary() {
        val vehicle = MockVehicleState()
        show(vehicle)
        compose.onNode(isToggleable()).performClick().assertIsOn()
        compose.onNodeWithText("制冷").performClick()
        compose.onNodeWithText("内循环").performClick()
        step("风量", "−").performClick().performClick()
        step("风量", "−").assertIsNotEnabled()
        compose.onNodeWithText("前挡除雾").performClick().assertIsSelected()
        compose.onNodeWithText("后挡除雾").performClick().assertIsSelected()
        compose.onNodeWithText("收起").performClick()
        compose.onNodeWithText("制冷模式 · 风量1档 · 内循环 · 吹脸").assertExists()
        assertTrue(vehicle.isAcOn)
        assertTrue(vehicle.climateState.frontDefrost)
        assertTrue(vehicle.climateState.rearDefrost)
    }
}
