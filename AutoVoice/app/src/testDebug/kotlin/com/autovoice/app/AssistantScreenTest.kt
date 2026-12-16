package com.autovoice.app

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.app.navigation.NavigationPanel
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.navigation.Step
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AssistantScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun finishAndContinueFollowTheDisplayedRecordingState() {
        var state by mutableStateOf(UiState(recording = true, engineReady = true))
        val actions = mutableListOf<String>()
        compose.setContent {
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
            TaskIdentity("interaction", "task", version), "choice", "目的地",
            listOf("id" to "南站"), null, Step.CHOOSE_STOP, "target", false,
        )
        var displayed by mutableStateOf(panel(1))
        val selections = mutableListOf<NavigationPanel>()
        compose.setContent {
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
