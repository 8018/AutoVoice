package com.autovoice.app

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

    @Test fun navigationUsesTheRequestedUriAndStartsANewTaskFromTheApplication() {
        val uri = "androidamap://navi?sourceApplication=autovoice&lat=31.2&lon=121.4"
        assertTrue(AndroidNavigationLauncher(app).launch(uri))
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.dataString)
        assertEquals("com.autonavi.minimap", intent.`package`)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
}
