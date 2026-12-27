package com.autovoice.app.ui

import com.autovoice.app.setAppContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.app.presentation.DemoMode
import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import com.autovoice.app.health.CapabilitySummary
import com.autovoice.business.TravelGuideSnapshot
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoiceScreenTest {
    @get:Rule val compose = createComposeRule()

    private var state by mutableStateOf(UiState(capabilities = CapabilitySummary(canSubmitText = true)))
    private var systemAssistant by mutableStateOf(false)

    private fun showScreen(
        submit: (String) -> Boolean = { error("Unexpected text submission") },
        navigation: @androidx.compose.runtime.Composable () -> Unit = {},
        dismissGuide: (String) -> Unit = { error("Unexpected dismissal") },
    ) {
        compose.setAppContent {
            VoiceScreen(
                state = state,
                systemAssistant = systemAssistant,
                onModeChange = { state = state.copy(mode = it) },
                onWeakNetworkChange = { state = state.copy(weakNetwork = it) },
                onSelectDoa = { state = state.copy(simulatedDoa = it) },
                onSubmitText = submit,
                navigationPanel = navigation,
                onSaveCurrentNavigationPlace = {},
                onDeleteSavedNavigationPlace = {},
                onConfirmSavedNavigationPlace = {},
                onCancelSavedNavigationPlace = {},
                onRefreshSavedPlaces = {},
                onDismissTravelGuide = dismissGuide,
            )
        }
    }

    @Test fun followUpProjectsListeningAndReturnsToIdle() {
        state = state.copy(sessionState = VoiceUiPhase.LISTENING, followUp = FollowUpPhase.LISTENING)
        showScreen()
        compose.onNodeWithText("聆听中…").assertIsDisplayed()
        compose.runOnIdle {
            state = state.copy(sessionState = VoiceUiPhase.IDLE, followUp = FollowUpPhase.ENDED)
        }
        compose.onNodeWithText("聆听中…").assertDoesNotExist()
        compose.onNodeWithText("空闲").assertIsDisplayed()
    }

    @Test fun connectingHeaderAndFailureRemainVisibleWithoutConversationCard() {
        systemAssistant = true
        state = state.copy(chatMode = true, recording = true)
        showScreen()
        compose.onNodeWithText("正在连接").assertIsDisplayed()
        compose.onNodeWithText("正在听").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(chatMode = false, recording = false, chatError = "请重新进入") }
        compose.onNodeWithText("请重新进入").assertIsDisplayed()
        compose.onNodeWithText("闲聊模式").assertDoesNotExist()
    }

    @Test fun chatModeRemainsVisibleWithOrWithoutTheConversationCardUntilExit() {
        state = state.copy(chatMode = true, chatReady = true, sessionState = VoiceUiPhase.SPEAKING)
        showScreen()
        compose.onNodeWithText("闲聊模式").assertIsDisplayed()
        compose.runOnIdle { systemAssistant = true }
        compose.onNodeWithText("闲聊模式").assertIsDisplayed()
        compose.onNodeWithText("播报中…").assertIsDisplayed()
        compose.onNodeWithText("用日语聊", substring = true).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(chatMode = false) }
        compose.onNodeWithText("闲聊模式").assertDoesNotExist()
        compose.onNodeWithText("退出闲聊", substring = true).assertDoesNotExist()
    }

    @Test fun rejectedTextRemainsEditableAndOnlyAnAcceptedRetryClearsTheDraft() {
        val submissions = mutableListOf<String>()
        showScreen(submit = { text ->
            submissions += text
            val accepted = submissions.size > 1
            state = state.copy(textInputError = if (accepted) null else "稍后再试")
            accepted
        })

        val field = compose.onNode(hasSetTextAction())
        val send = compose.onNodeWithText("发送")
        field.performScrollTo().performTextInput("  ")
        send.assertIsNotEnabled()
        field.performTextReplacement("打开空调")
        send.performClick()
        compose.onNodeWithText("稍后再试").assertExists()
        field.assertTextContains("打开空调")

        send.performClick()
        assertEquals(listOf("打开空调", "打开空调"), submissions)
        field.assertTextContains("")
        send.assertIsNotEnabled()
        compose.onNodeWithText("稍后再试").assertDoesNotExist()
    }

    @Test fun voiceInputAndMissingTextRouteBlockSendingWithoutLosingTheDraft() {
        showScreen()
        val field = compose.onNodeWithText("输入文字指令")
        val send = compose.onNodeWithText("发送")
        field.performScrollTo().performTextInput("去机场")
        send.assertIsEnabled()
        compose.runOnIdle { state = state.copy(recording = true, sessionState = VoiceUiPhase.LISTENING) }
        field.assertIsNotEnabled()
        send.assertIsNotEnabled()
        compose.onNodeWithText("我在听，请说").assertExists()
        compose.runOnIdle { state = state.copy(recording = false, chatMode = true) }
        send.assertIsNotEnabled()
        compose.onNodeWithText("持续聆听中").assertDoesNotExist()
        compose.onNodeWithText("正在连接").assertExists()
        compose.runOnIdle { state = state.copy(recording = true, chatReady = true) }
        send.assertIsNotEnabled()
        compose.onNodeWithText("持续聆听中").assertExists()
        compose.runOnIdle { state = state.copy(chatMode = false, chatReady = false, recording = false, capabilities = CapabilitySummary()) }
        send.assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(capabilities = CapabilitySummary(canSubmitText = true)) }
        field.assertIsEnabled().assertTextContains("去机场")
        send.assertIsEnabled()
    }

    @Test fun settingsReplaceTheConsoleAndReflectTheSelectedModeAndNetwork() {
        showScreen()
        compose.onNodeWithText("左后").performScrollTo().performClick()
        compose.onNodeWithText("左后").assertIsSelected()
        assertEquals(3, state.simulatedDoa)
        compose.onNodeWithText("设置").performScrollTo().performClick()
        compose.onNodeWithText("车辆概览").assertDoesNotExist()
        compose.onNodeWithText("离线").assertIsSelected()
        compose.onNodeWithText("在线").performScrollTo().performClick().assertIsSelected()
        compose.onNode(isToggleable()).performScrollTo().assertIsOff().performClick().assertIsOn()
        assertEquals(DemoMode.DEMO_FULL, state.mode)
        compose.onNodeWithText("返回").performScrollTo().performClick()
        compose.onNodeWithText("车辆概览").assertExists()
        compose.onNodeWithText("识别模式").assertDoesNotExist()
    }

    @Test fun navigationRemainsAvailableAcrossEngineStartup() {
        state = state.copy(assemblyReady = false)
        showScreen(navigation = { androidx.compose.material3.Text("导航选择") })
        compose.onNodeWithText("导航选择").assertExists()
        compose.runOnIdle { state = state.copy(assemblyReady = true) }
        compose.onNodeWithText("导航选择").assertExists()
    }

    @Test fun onlyTheInAppConsoleShowsTheGuideAndDismissesTheCurrentTurn() {
        val first = TravelGuideSnapshot("first", visible = true, generating = true)
        state = state.copy(travelGuide = first)
        systemAssistant = true
        val closed = mutableListOf<String>()
        showScreen(dismissGuide = { closed += it })
        compose.onNodeWithText("车辆概览").assertDoesNotExist()
        compose.onNodeWithText("正在编排行程…").assertDoesNotExist()
        compose.onNodeWithText("设置").assertExists()
        compose.runOnIdle { systemAssistant = false }
        compose.onNodeWithText("正在编排行程…").assertIsDisplayed()
        compose.runOnIdle {
            state = state.copy(travelGuide = TravelGuideSnapshot("second", visible = true, error = "连接中断"))
        }
        compose.onNodeWithText("连接中断").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        assertEquals(listOf("second"), closed)
    }
}
