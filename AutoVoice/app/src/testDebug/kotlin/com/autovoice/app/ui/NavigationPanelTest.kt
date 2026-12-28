package com.autovoice.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.business.navigation.ExternalRouteAction
import com.autovoice.app.createRuntime
import com.autovoice.app.presentation.routeSummaries
import com.autovoice.business.navigation.NavigationPanel
import com.autovoice.app.navigation.NavigationRuntimeUi
import com.autovoice.navigation.Step
import com.autovoice.business.api.TaskKey
import com.autovoice.business.navigation.*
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

    @Test fun externalControlsUseTheDisplayedHandoffAndDoNotPretendToKnowProgress() {
        val end = NavigationTarget("南站", 31.1, 121.4)
        val via = NavigationTarget("学校", 31.2, 121.5)
        val shown = NavigationRuntimeUi(externalKey = "handoff-1", externalTrip = NavigationTrip(end, listOf(via)))
        var state by mutableStateOf(shown)
        val actions = mutableListOf<ExternalRouteAction>()
        compose.setContent {
            NavigationRuntimePanel(state, model.navigationRuntime, editExternal = { captured, action ->
                assertSame(shown, captured)
                actions += action
            })
        }
        compose.onNodeWithText("学校 → 南站").assertExists()
        compose.onNodeWithText("结束导航").assertDoesNotExist()
        compose.onNodeWithText("添加途经点").performClick()
        compose.onNodeWithText("删除途经点").performClick()
        compose.onNodeWithText("清除行程记录").performClick()
        compose.onNodeWithText("确认清除").assertExists()
        compose.runOnIdle { state = shown.copy(externalKey = "handoff-2", externalTrip = NavigationTrip(end)) }
        compose.onNodeWithText("确认清除").assertDoesNotExist()
        compose.onNodeWithText("删除途经点").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(ExternalRouteAction.ADD, ExternalRouteAction.DELETE), actions) }
    }

    @Test fun staleHandoffButtonReachesTheViewModelAndCannotOpenADraft() {
        val shown = NavigationRuntimeUi(externalKey = "expired",
            externalTrip = NavigationTrip(NavigationTarget("南站", 31.1, 121.4)))
        compose.setContent {
            NavigationRuntimePanel(shown, model.navigationRuntime, editExternal = model::editExternalRoute)
        }
        compose.onNodeWithText("添加途经点").performClick()
        compose.runOnIdle {
            assertEquals("行程记录已变化，请重新选择", model.uiState.value.lastReplyText)
            assertNull(model.uiState.value.navigationPanel)
        }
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

    @Test fun routeSummariesFollowTheExactQuestionPlanAndPathAcrossRedraws() {
        val panel = NavigationPanel(TaskKey("i", "t", 1), "e", "选择路线",
            listOf("path" to "推荐"), null, Step.ROUTES, "plan", false)
        val estimate = "40秒 · 800米 · 收费约2元"
        var state by mutableStateOf(com.autovoice.app.presentation.UiState(navigationPanel = panel,
            embedded = NavigationRuntimeUi(routeSummaries = mapOf(("plan" to "path") to estimate))))
        val drawn = mutableListOf<NavigationPanel>()
        val clicks = mutableListOf<Pair<NavigationPanel, String?>>()
        lateinit var host: android.view.View
        compose.setContent {
            host = androidx.compose.ui.platform.LocalView.current
            NavigationQuestion(panel, state.routeSummaries(panel), { drawn.add(it) }, { shown, id -> clicks += shown to id })
        }
        compose.onNodeWithText(estimate, useUnmergedTree = true).assertExists()
        // Robolectric can expose semantics before the first actual draw.
        compose.runOnIdle {
            val bitmap = android.graphics.Bitmap.createBitmap(host.width, host.height, android.graphics.Bitmap.Config.ARGB_8888)
            host.draw(android.graphics.Canvas(bitmap))
        }
        compose.onNodeWithText("1. 推荐").performClick()
        compose.runOnIdle {
            assertTrue(drawn.isNotEmpty() && drawn.all { it === panel })
            assertEquals(listOf(panel to "path"), clicks)
            assertTrue(state.copy(navigationPanel = null).routeSummaries(panel).isEmpty())
            state = state.copy(embedded = NavigationRuntimeUi(routeSummaries = mapOf(("next" to "path") to estimate)))
        }
        compose.onNodeWithText(estimate, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun staleChoicesCannotChangeTheCurrentTripOrAddressBook() {
        val stale = NavigationPanel(TaskKey("i", "t", 1), "e", "选择目的地",
            listOf("south" to "南站"), null, Step.CHOOSE_STOP, "destination", false)
        val before = model.uiState.value.savedPlaces
        compose.setContent { NavigationQuestion(stale, emptyMap(), model::navigationDrawn, model::navigationClick, model::saveNavigationCandidate) }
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
