package com.autovoice.app.ui

import com.autovoice.app.setAppContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w480dp-h900dp")
class AssistantSetupPanelTest {
    @get:Rule val compose = createComposeRule()
    private var state by mutableStateOf(AssistantSetupState(
        micGranted = false, active = false, enabled = false, wakeListening = false,
        message = "", engineReady = false, recording = false,
        permissionsExpanded = false, showFileAccess = false,
    ))
    private val events = mutableListOf<SetupAction>()

    private fun show() {
        compose.setAppContent { Column { AssistantSetupPanel(state) { events += it } } }
    }

    @Test fun chatOffersOnlyExplicitExitForManualInput() {
        state = state.copy(chatMode = true, micGranted = true, recording = true)
        show()
        compose.onNodeWithText("说完了").assertDoesNotExist()
        compose.onNodeWithText("结束闲聊").performClick()
        assertEquals(listOf(SetupAction.EXIT_CHAT), events)
    }

    @Test fun manualInputRequiresPermissionAndReadyEngine() {
        show()
        compose.onNodeWithText("应用内试说").assertDoesNotExist()
        compose.onNodeWithText("允许麦克风访问").performClick()
        compose.runOnIdle { state = state.copy(micGranted = true) }
        compose.onNodeWithText("应用内试说").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(engineReady = true) }
        compose.onNodeWithText("应用内试说").performClick()
        compose.runOnIdle { state = state.copy(recording = true) }
        compose.onNodeWithText("说完了").performClick()
        assertEquals(listOf(SetupAction.MIC, SetupAction.START_INPUT, SetupAction.FINISH_INPUT), events)
    }

    @Test fun systemAssistantShowsWakeProgressAndRoutesActions() {
        state = state.copy(active = true)
        show()
        compose.onNodeWithText("试说一句").assertIsNotEnabled()
        compose.onNodeWithText("开启后台唤醒").performClick()
        compose.runOnIdle { state = state.copy(enabled = true, micGranted = true, message = "等待中") }
        compose.onNodeWithText("等待中").assertExists()
        compose.onNodeWithText("正在启动唤醒").assertExists()
        compose.runOnIdle { state = state.copy(wakeListening = true) }
        compose.onNodeWithText("正在监听「小麦小麦」或「你好麦麦」").assertExists()
        compose.onNodeWithText("查看应用耗电管理").performClick()
        compose.onNodeWithText("试说一句").performClick()
        compose.onNodeWithText("停止后台唤醒").performClick()
        assertEquals(listOf(SetupAction.ENABLE_WAKE, SetupAction.POWER, SetupAction.TRY_WINDOW, SetupAction.STOP_WAKE), events)
    }

    @Test fun optionalPermissionsAreOnlyOfferedWhenExpanded() {
        show()
        compose.onNodeWithText("允许导航定位").assertDoesNotExist()
        compose.onNodeWithText("导航定位与离线资源权限").performClick()
        assertEquals(listOf(SetupAction.TOGGLE_PERMISSIONS), events)
        compose.runOnIdle { state = state.copy(permissionsExpanded = true) }
        compose.onNodeWithText("管理讯飞离线资源文件访问").assertDoesNotExist()
        compose.onNodeWithText("允许导航定位").performClick()
        compose.runOnIdle { state = state.copy(showFileAccess = true) }
        compose.onNodeWithText("管理讯飞离线资源文件访问").performClick()
        assertEquals(listOf(SetupAction.TOGGLE_PERMISSIONS, SetupAction.LOCATION, SetupAction.FILES), events)
    }
}
