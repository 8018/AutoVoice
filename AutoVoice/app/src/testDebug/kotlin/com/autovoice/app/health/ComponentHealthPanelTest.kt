package com.autovoice.app.health

import android.content.ClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.autovoice.voicecore.health.*
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ComponentHealthPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recreatedExpandedPanelResetsItsLocalCollapseState() {
        val generation = androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent {
            androidx.compose.runtime.key(generation.intValue) {
                ComponentHealthPanel(ComponentHealthSnapshot(), alwaysExpanded = true)
            }
        }
        compose.onNodeWithText("收起组件状态").performClick()
        compose.onNodeWithText("复制脱敏诊断").assertDoesNotExist()
        compose.runOnIdle { generation.intValue++ }
        compose.onNodeWithText("复制脱敏诊断").assertIsDisplayed()
    }

    @Test fun panelPrioritizesFailuresAndRedactsVendorDetailsOnScreenAndInClipboard() {
        val error = ComponentError(ErrorCode.MODEL_MISSING, message = "secret/model.bin", suggestion = "secret/key")
        val model = ComponentStatus(ComponentDescriptor("local.asr", "firered.ctc.int8", "open"), 1,
            lifecycle = Lifecycle.FAILED, health = Health.UNAVAILABLE, error = error)
        val wake = ComponentStatus(ComponentDescriptor("wake", "iflytek.ivw", "open"), 1,
            lifecycle = Lifecycle.BLOCKED, rootCauseId = "iflytek.runtime")
        val mic = ComponentStatus(ComponentDescriptor("capture", "android", "open"), 1,
            lifecycle = Lifecycle.READY, health = Health.HEALTHY, durationMs = 23)
        val snapshot = ComponentHealthSnapshot(components = listOf(model, wake, mic).associateBy { it.componentId })
        compose.setContent { ComponentHealthPanel(snapshot) }

        compose.onNodeWithText("组件状态").performClick()
        compose.onNodeWithText("本地识别：初始化失败").assertIsDisplayed()
        compose.onNodeWithText("模型资源尚未就绪", substring = true).assertExists()
        compose.onNodeWithText("secret", substring = true).assertDoesNotExist()
        compose.onNodeWithText("受语音授权影响").assertExists()
        compose.onNodeWithText("麦克风：就绪").assertDoesNotExist()
        compose.onNodeWithText("显示正常组件").performClick()
        compose.onNodeWithText("麦克风：就绪").assertExists()
        compose.onNodeWithText("准备耗时 23ms").assertExists()
        compose.onNodeWithText("折叠正常组件").performClick()
        compose.onNodeWithText("麦克风：就绪").assertDoesNotExist()
        compose.onNodeWithText("复制脱敏诊断").performClick()
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)!!
        val copied = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied.contains("MODEL_MISSING"))
        assertFalse(copied.contains("secret"))
    }
}
