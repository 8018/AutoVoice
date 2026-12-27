package com.autovoice.app.ui

import com.autovoice.app.setAppContent
import android.text.Spanned
import android.text.style.ClickableSpan
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.allViews
import com.autovoice.business.TravelGuideSnapshot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GuideReaderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun streamSamplesTheLatestTextThenImmediatelySwitchesToTheFinalDocument() {
        var guide by mutableStateOf(TravelGuideSnapshot("t1", visible = true, generating = true))
        compose.setAppContent { GuideReader(guide) {} }
        compose.onNodeWithText("正在整理景点", substring = true).assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { guide = guide.copy(markdown = "# 上海\n") }
            compose.mainClock.advanceTimeBy(64)
            compose.runOnIdle { guide = guide.copy(markdown = "# 上海两日游\n") }
            compose.mainClock.advanceTimeBy(160)
            compose.onNodeWithText("上海两日游").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle {
            guide = guide.copy(generating = false, markdown = "# 上海周末游\n## 第一天 外滩\n步行")
        }
        compose.onNodeWithText("上海周末游").assertIsDisplayed()
        compose.onNodeWithText("外滩").assertIsDisplayed()
        compose.onNodeWithText("正在编排行程…").assertDoesNotExist()
    }

    @Test fun dayTabScrollsToTheChosenSectionAndAnotherTurnResetsTheReader() {
        val body = "步行前往下一站。\n\n".repeat(40)
        var guide by mutableStateOf(TravelGuideSnapshot("t1", visible = true,
            markdown = "# 上海\n## Day 1 外滩\n$body\n## Day 2 豫园\n逛园林"))
        compose.setAppContent { GuideReader(guide) {} }
        compose.onNode(hasText("第一天") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("第二天") and hasClickAction()).performClick().assertIsSelected()
        compose.onNodeWithText("豫园").assertIsDisplayed()
        compose.runOnIdle { guide = guide.copy(turnId = "t2", markdown = "# 杭州\n## 第一天 西湖\n游船") }
        compose.onNodeWithText("杭州").assertIsDisplayed()
        compose.onNodeWithText("豫园").assertDoesNotExist()
        compose.onNodeWithText("第二天").assertDoesNotExist()
    }

    @Test fun ordinaryReplyRetainsTheLinkLabelButOnlyTheGuideHasAClickableLink() {
        val markdown = "交通\n\n查看[路线](https://example.org/trip)"
        var reading by mutableStateOf(false)
        compose.setAppContent {
            if (reading) GuideReader(TravelGuideSnapshot("t1", visible = true, markdown = markdown)) {}
            else ReplyMarkdown(markdown)
        }
        fun linkCount() = compose.runOnIdle {
            val text = compose.activity.window.decorView.allViews.filterIsInstance<TextView>()
                .single { it.text.contains("查看路线") }.text as Spanned
            assertFalse(text.contains("https://"))
            text.getSpans(0, text.length, ClickableSpan::class.java).size
        }
        assertEquals(0, linkCount())
        compose.runOnIdle { reading = true }
        assertEquals(1, linkCount())
    }
}
