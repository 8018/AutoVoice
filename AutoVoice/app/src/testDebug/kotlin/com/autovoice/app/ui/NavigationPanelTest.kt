package com.autovoice.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.app.createRuntime
import com.autovoice.app.navigation.NavigationPanel
import com.autovoice.app.navigation.NavigationRuntimeUi
import com.autovoice.navigation.Step
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.navigation.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w480dp-h900dp")
class NavigationPanelTest {
    @get:Rule val compose = createComposeRule()
    private val service = createRuntime(RuntimeEnvironment.getApplication())
    private val model = service.get().model

    @After fun release() { service.destroy() }

    @Test fun decliningEmbeddedNavigationLeavesExternalModeAvailable() {
        compose.setContent {
            NavigationRuntimePanel(NavigationRuntimeUi(sdkConfigured = true), model.navigationRuntime)
        }
        compose.onNodeWithText("启用高德内嵌导航").performClick()
        compose.onNodeWithText("同意并启用").assertExists()
        compose.onNodeWithText("继续使用高德地图").performClick()
        compose.onNodeWithText("同意并启用").assertDoesNotExist()
        assertFalse(model.navigationRuntime.embeddedAvailable)
    }

    @Test fun activeTripShowsFreshProgressAndRequiresStopConfirmation() {
        val id = MapTripIdentity("trip", 1, "path")
        val station = NavigationTarget("南站", 31.1, 121.4)
        val search = MapSearch("op", id, listOf(MapAlongStop(station, 500)))
        val snapshot = NavigationRouteSnapshot(active = MapActiveTrip(id, NavigationTrip(station)), search = search)
        var state by mutableStateOf(NavigationRuntimeUi(snapshot = snapshot, freshProgress = MapProgress(id, 0, 1500, 80)))
        compose.setContent { NavigationRuntimePanel(state, model.navigationRuntime) }
        compose.onNodeWithText("前往南站").assertExists()
        compose.onNodeWithText("剩余1.5公里 · 还要约2分钟").assertExists()
        compose.onNodeWithText("1. 南站 · 预计绕行500米").assertExists()
        compose.onNodeWithText("结束导航").performClick()
        compose.onNodeWithText("结束导航？").assertExists()
        compose.onNodeWithText("继续导航").performClick()
        compose.onNodeWithText("结束导航？").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(snapshot = snapshot.copy(stopping = "stop", search = null), freshProgress = null) }
        compose.onNodeWithText("结束导航").assertIsNotEnabled()
        compose.onNodeWithText("刷新导航状态").assertExists()
        compose.onNodeWithText("沿途搜索").assertDoesNotExist()
        compose.onNodeWithText("剩余时间和里程暂时未知").assertExists()
    }

    @Test fun staleChoicesCannotChangeTheCurrentTripOrAddressBook() {
        val stale = NavigationPanel(TaskIdentity("i", "t", 1), "e", "选择目的地",
            listOf("south" to "南站"), null, Step.CHOOSE_STOP, "destination", false)
        val before = model.uiState.value.savedPlaces
        compose.setContent { NavigationQuestion(stale, model, allowSave = true) }
        compose.onNodeWithText("1. 南站").performClick()
        compose.onNodeWithText("设为" + SavedPlaceKind.entries.first().label).performClick()
        compose.onNodeWithText("取消草稿").performClick()
        compose.runOnIdle {
            assertNull(model.uiState.value.navigationPanel)
            assertEquals(before, model.uiState.value.savedPlaces)
            assertNull(model.navigationRuntime.activeTrip())
        }
    }
}
