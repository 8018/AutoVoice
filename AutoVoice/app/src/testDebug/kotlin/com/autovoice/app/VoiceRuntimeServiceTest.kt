package com.autovoice.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowVoiceInteractionService
import java.time.Duration

internal fun createRuntime(app: Application) = Robolectric.buildService(VoiceRuntimeService::class.java).apply {
    val factory = viewModelFactory {
        initializer { MainViewModel(app, sessionFactory = FakeVoiceSessionFactory()) }
    }
    ViewModelProvider(get(), factory)[MainViewModel::class.java]
    create()
}

@RunWith(RobolectricTestRunner::class)
class VoiceRuntimeServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val controller = createRuntime(app)
    private val service = controller.get()
    private val notifications = app.getSystemService(NotificationManager::class.java)!!
    private val audio = app.getSystemService(AudioManager::class.java)!!
    private val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java)!!)
    private val main = shadowOf(Looper.getMainLooper())

    @Before fun allowMonitoring() {
        ShadowVoiceInteractionService.setActiveService(ComponentName(app, AssistantService::class.java))
        shadowOf(app).grantPermissions(RECORD_AUDIO, POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After fun destroy() {
        controller.destroy()
    }

    private fun start() {
        assertTrue("active assistant", service.isAssistant())
        assertTrue("microphone available", service.canListen())
        val result = service.onStartCommand(Intent(VoiceRuntimeService.START), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    private fun screenEvent(action: String) {
        app.sendBroadcast(Intent(action))
        main.idle()
    }

    private fun notice() = notifications.activeNotifications.single().notification

    @Test fun recordingRequiresPermissionAnUnlockedScreenAndAnAvailableAudioRoute() {
        assertTrue(app.canListen())
        audio.isMicrophoneMute = true
        assertFalse(app.canListen())
        audio.isMicrophoneMute = false
        audio.mode = AudioManager.MODE_IN_CALL
        assertFalse(app.canListen())
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        assertFalse(app.canListen())
        audio.mode = AudioManager.MODE_NORMAL
        keyguard.setKeyguardLocked(true)
        assertFalse(app.canListen())
        keyguard.setKeyguardLocked(false)
        assertTrue(app.canListen())
        shadowOf(app).denyPermissions(RECORD_AUDIO)
        assertFalse(app.canListen())
    }

    @Test fun blockedNotificationsPreventForegroundRecording() {
        shadowOf(notifications).setNotificationsEnabled(false)
        start()
        assertFalse(service.monitoring.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(notifications.activeNotifications.isEmpty())
        assertTrue(service.message.value.contains("通知权限"))
    }

    @Test fun lockClosesTheWindowAndOnlyUnlockRestoresMonitoring() {
        start()
        assertTrue(service.message.value, service.monitoring.value)
        var closed = 0
        service.attachWindow { closed++ }
        keyguard.setKeyguardLocked(true)
        screenEvent(Intent.ACTION_SCREEN_OFF)
        assertEquals(1, closed)
        assertTrue(service.monitoring.value)
        assertEquals(listOf("恢复监听", "停止监听"), notice().actions.map { it.title })
        screenEvent(Intent.ACTION_SCREEN_ON)
        main.idleFor(Duration.ofSeconds(31))
        assertEquals("恢复监听", notice().actions.first().title)
        keyguard.setKeyguardLocked(false)
        screenEvent(Intent.ACTION_USER_PRESENT)
        assertTrue(service.monitoring.value)
        assertEquals("停止监听", notice().actions.single().title)
        assertEquals(1, closed)
    }

    @Test fun staleResumeActionCannotReenableMonitoringAfterExplicitStop() {
        start()
        screenEvent(Intent.ACTION_SCREEN_OFF)
        val actions = notice().actions.associate { it.title to shadowOf(it.actionIntent).savedIntent }
        service.onStartCommand(actions.getValue("停止监听"), 0, 2)
        assertFalse(service.monitoring.value)
        assertTrue(notifications.activeNotifications.isEmpty())
        service.onStartCommand(actions.getValue("恢复监听"), 0, 3)
        assertFalse(service.monitoring.value)
        assertEquals(3, shadowOf(service).stopSelfId)
    }

    @Test fun permissionLossDuringMonitoringRemovesTheNotificationAndStopsTheService() {
        start()
        assertTrue(service.monitoring.value)
        shadowOf(app).denyPermissions(RECORD_AUDIO)
        screenEvent(Intent.ACTION_USER_PRESENT)
        assertFalse(service.monitoring.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(notifications.activeNotifications.isEmpty())
    }

    @Test fun failedWakeWindowKeepsMonitoringUntilStartupTimesOut() {
        start()
        service.model.onKeyword!!.invoke()
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(service.monitoring.value)
        assertTrue(service.message.value.contains("仍在监听"))
        main.idleFor(Duration.ofSeconds(29))
        assertFalse(service.monitoring.value)
        assertTrue(service.message.value.contains("唤醒未就绪"))
    }
}
