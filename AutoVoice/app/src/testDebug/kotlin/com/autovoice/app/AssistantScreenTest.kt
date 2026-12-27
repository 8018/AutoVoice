package com.autovoice.app

import com.autovoice.app.presentation.FollowUpPhase
import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.business.navigation.NavigationPanel
import com.autovoice.business.api.TaskKey
import com.autovoice.navigation.Step
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AssistantScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun followUpSurvivesRecompositionAndClosesOnlyWhenExpired() {
        var state by mutableStateOf(UiState(sessionState = VoiceUiPhase.LISTENING,
            followUp = FollowUpPhase.LISTENING, lastReplyText = "本地新闻"))
        var closes = 0
        compose.setAppContent { AssistantScreen(state, null, { closes++ }, {}, {}) }
        compose.onNodeWithText("可以继续说").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(engineReady = true) }
        compose.mainClock.advanceTimeBy(8_100)
        compose.onNodeWithText("可以继续说").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, closes)
            state = state.copy(sessionState = VoiceUiPhase.IDLE, followUp = FollowUpPhase.ENDED)
        }
        compose.runOnIdle { assertEquals(1, closes) }
    }

    @Test fun failedStartClearsChatAndShowsRetryInsteadOfListening() {
        compose.setAppContent {
            AssistantScreen(UiState(chatError = "连接中断，请重新进入"), null, {}, {}, {})
        }
        compose.onNodeWithText("连接中断，请重新进入").assertIsDisplayed()
        compose.onNodeWithText("闲聊模式").assertDoesNotExist()
        compose.onNodeWithText("正在听").assertDoesNotExist()
    }

    @Test fun connectingDoesNotShowListeningOrCloseAtOrdinaryTimeout() {
        compose.mainClock.autoAdvance = false
        var closed = false
        compose.setAppContent {
            AssistantScreen(UiState(chatMode = true, recording = true), null, { closed = true }, {}, {})
        }
        compose.mainClock.advanceTimeBy(8_100)
        compose.onNodeWithText("正在连接").assertIsDisplayed()
        compose.onNodeWithText("正在听").assertDoesNotExist()
        compose.onNodeWithText("说完了").assertDoesNotExist()
        check(!closed)
    }

    @Test fun chatKeepsPhaseVisibleAndHidesManualActionsUntilExit() {
        var state by mutableStateOf(UiState(chatMode = true, chatReady = true, recording = true, engineReady = true))
        compose.setAppContent { AssistantScreen(state, null, {}, {}, {}) }
        compose.onNodeWithText("闲聊模式").assertIsDisplayed()
        compose.onNodeWithText("正在听").assertIsDisplayed()
        compose.onNodeWithText("退出闲聊", substring = true).assertIsDisplayed()
        compose.onNodeWithText("说完了").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(recording = false, lastReplyText = "完成") }
        compose.onNodeWithText("继续说").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(chatMode = false) }
        compose.onNodeWithText("闲聊模式").assertDoesNotExist()
        compose.onNodeWithText("继续说").assertIsDisplayed()
    }

    @Test fun finishAndContinueFollowTheDisplayedRecordingState() {
        var state by mutableStateOf(UiState(recording = true, engineReady = true))
        val actions = mutableListOf<String>()
        compose.setAppContent {
            AssistantScreen(state, null, {},
                onFinish = { actions += "finish" }, onContinue = { actions += "continue" })
        }
        compose.onNodeWithText("继续说").assertDoesNotExist()
        compose.onNodeWithText("说完了").performClick()
        compose.runOnIdle { state = state.copy(recording = false, lastReplyText = "完成") }
        compose.onNodeWithText("说完了").assertDoesNotExist()
        compose.onNodeWithText("继续说").performClick()
        assertEquals(listOf("finish", "continue"), actions)
    }

    @Test fun candidateClickIncludesTheDisplayedSelectionVersion() {
        fun panel(version: Long) = NavigationPanel(
            TaskKey("interaction", "task", version.toInt()), "choice", "目的地",
            listOf("id" to "南站"), null, Step.CHOOSE_STOP, "target", false,
        )
        var displayed by mutableStateOf(panel(1))
        val selections = mutableListOf<NavigationPanel>()
        compose.setAppContent {
            AssistantScreen(UiState(navigationPanel = displayed), null, {}, {}, {}) { current ->
                androidx.compose.material3.Button(onClick = { selections += current }) {
                    androidx.compose.material3.Text(current.options.single().second)
                }
            }
        }
        compose.runOnIdle { displayed = panel(2) }
        compose.onNodeWithText("南站").performClick()
        assertEquals(listOf(displayed), selections)
    }
}
