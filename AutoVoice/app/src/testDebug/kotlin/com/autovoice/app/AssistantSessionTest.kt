package com.autovoice.app

import android.Manifest.permission.RECORD_AUDIO
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowVoiceInteractionService
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class AssistantSessionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private val host = Robolectric.buildService(AssistantSessions::class.java).create()
    private val session = host.get().onNewSession(null)
    private val main = shadowOf(Looper.getMainLooper())

    @Before fun create() {
        shadowOf(session).create()
        ShadowVoiceInteractionService.setActiveService(ComponentName(app, AssistantService::class.java))
    }

    @After fun destroy() {
        session.finish()
        host.destroy()
    }

    @Test fun missingMicrophonePermissionShowsAnErrorWithoutConnectingToTheEngine() {
        shadowOf(app).denyPermissions(RECORD_AUDIO)
        session.show(null, 0)
        compose.onNodeWithText("暂不可用", substring = true).assertIsDisplayed()
        assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
        compose.onNodeWithText("关闭").performClick()
        main.idle()
        assertFalse(shadowOf(session).isWindowVisible)
    }

    @Test fun engineTimeoutShowsAnErrorAndLockScreenReleasesTheBinding() {
        val runtime = createRuntime(app)
        try {
            shadowOf(app).grantPermissions(RECORD_AUDIO)
            shadowOf(app).setComponentNameAndServiceForBindService(
                ComponentName(app, VoiceRuntimeService::class.java), runtime.get().onBind(Intent()))
            session.show(null, 0)
            compose.onNodeWithText("正在准备", substring = true).assertIsDisplayed()
            assertEquals(1, shadowOf(app).boundServiceConnections.size)
            main.idleFor(Duration.ofSeconds(15))
            compose.onNodeWithText("暂不可用", substring = true).assertIsDisplayed()
            session.onLockscreenShown()
            main.idle()
            assertFalse(shadowOf(session).isWindowVisible)
            assertTrue(shadowOf(app).boundServiceConnections.isEmpty())
        } finally {
            runtime.destroy()
        }
    }
}
