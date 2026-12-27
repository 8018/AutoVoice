package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class VoicePlatformTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun legacyOnlineModeAndPersistedOfflineModeSurviveRepositoryRecreation() {
        app.getSharedPreferences("autovoice_settings", Context.MODE_PRIVATE)
            .edit().putString("demo_mode", "DEMO_DEV").apply()
        val modes = PreferencesModeRepository(app)
        assertEquals(DemoMode.DEMO_FULL, modes.load())
        modes.save(DemoMode.DEMO_OFFLINE)
        assertEquals(DemoMode.DEMO_OFFLINE, PreferencesModeRepository(app).load())
    }

    @Test fun explicitRefusalAndLostReplyAreDifferentOutcomes() {
        val context = object : android.content.ContextWrapper(app) {
            var accepted = false
            override fun startActivity(intent: Intent) {
                if (!accepted) throw android.content.ActivityNotFoundException()
                super.startActivity(intent)
                error("lost reply")
            }
        }
        val launch = AndroidNavigationLauncher(context).prepare("androidamap://navi")
        org.junit.Assert.assertFalse(launch.open())
        context.accepted = true
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { launch.open() }
        assertEquals("androidamap://navi", shadowOf(app).nextStartedActivity.dataString)
    }

    @Test fun navigationUsesTheRequestedUriAndStartsANewTaskFromTheApplication() {
        val uri = "androidamap://navi?sourceApplication=autovoice&lat=31.2&lon=121.4"
        assertTrue(AndroidNavigationLauncher(app).prepare(uri).open())
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.dataString)
        assertEquals("com.autonavi.minimap", intent.`package`)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
}
