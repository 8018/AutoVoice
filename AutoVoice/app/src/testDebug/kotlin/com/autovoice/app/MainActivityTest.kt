package com.autovoice.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.RECORD_AUDIO
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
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
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowVoiceInteractionService

@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication()
    private val runtime = createRuntime(app)
    private val service = runtime.get()
    private val activity = Robolectric.buildActivity(MainActivity::class.java)

    @Before fun connect() {
        val target = ComponentName(app, VoiceRuntimeService::class.java)
        shadowOf(app).setComponentNameAndServiceForBindService(target, service.onBind(Intent()))
    }

    @After fun destroy() {
        activity.close()
        runtime.destroy()
    }

    @Test fun pageRechecksPermissionAfterResumeAndReleasesTheServiceOnDestroy() {
        shadowOf(app).denyPermissions(RECORD_AUDIO)
        activity.setup()
        compose.onNodeWithText("允许麦克风访问").assertIsDisplayed()
        compose.onNodeWithText("应用内试说").assertDoesNotExist()
        assertSame(service, activity.get().runtime)
        assertEquals(AudioManager.STREAM_MUSIC, activity.get().volumeControlStream)
        activity.pause().stop()
        shadowOf(app).grantPermissions(RECORD_AUDIO)
        activity.restart().start().resume()
        compose.onNodeWithText("允许麦克风访问").assertDoesNotExist()
        compose.onNodeWithText("应用内试说").assertIsNotEnabled()
        compose.onNodeWithText("开启后台唤醒").assertDoesNotExist()
        activity.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(activity.get().runtime)
    }

    @Test fun offlineResourceSettingsTargetThisFlavorWhenFileAccessIsMissing() {
        ShadowEnvironment.addExternalDir("sdcard")
        shadowOf(app.getSystemService(AppOpsManager::class.java)!!).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED,
        )
        activity.setup()
        compose.onNodeWithText("导航定位与离线资源权限").performScrollTo().performClick()
        compose.onNodeWithText("允许导航定位").assertExists()
        compose.onNodeWithText("管理讯飞离线资源文件访问").performScrollTo().performClick()
        assertEquals("package:${app.packageName}", shadowOf(app).nextStartedActivity.dataString)
    }

    @Test fun defaultAssistantStartsWakeOnlyOnClickAndCanStopItFromThePage() {
        ShadowVoiceInteractionService.setActiveService(ComponentName(app, AssistantService::class.java))
        shadowOf(app).grantPermissions(RECORD_AUDIO, POST_NOTIFICATIONS)
        activity.setup()
        compose.onNodeWithText("开启后台唤醒").assertExists()
        compose.onNodeWithText("应用内试说").assertDoesNotExist()
        assertFalse(service.monitoring.value)
        shadowOf(app).clearStartedServices()
        compose.onNodeWithText("开启后台唤醒").performScrollTo().performClick()
        val request = shadowOf(app).nextStartedService
        assertEquals(ComponentName(app, VoiceRuntimeService::class.java), request.component)
        assertEquals(VoiceRuntimeService.START, request.action)
        service.onStartCommand(request, 0, 1)
        compose.onNodeWithText("正在启动唤醒").assertExists()
        compose.onNodeWithText("停止后台唤醒").performScrollTo().performClick()
        compose.onNodeWithText("开启后台唤醒").assertExists()
        assertFalse(service.monitoring.value)
    }
}
