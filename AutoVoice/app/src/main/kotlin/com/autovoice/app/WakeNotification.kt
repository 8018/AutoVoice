package com.autovoice.app

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.autovoice.app.VoiceRuntimeService.Companion.RESUME
import com.autovoice.app.VoiceRuntimeService.Companion.STOP

internal class WakeNotification(private val service: VoiceRuntimeService) {
    private val manager = service.getSystemService(NotificationManager::class.java)!!

    fun createChannel() {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "后台语音唤醒", NotificationManager.IMPORTANCE_LOW))
    }

    fun enabled() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun notification(paused: Boolean, message: String): Notification {
        val stop = PendingIntent.getService(service, 0, Intent(service, VoiceRuntimeService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(service, 0, Intent(service, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(service, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("小麦 · 后台唤醒").setOnlyAlertOnce(true)
            .setContentText(if (paused) "麦克风已暂停，${service.pauseReason.value}" else message.ifBlank { "正在使用麦克风检测「小麦小麦」或「你好麦麦」" })
            .setOngoing(true).setContentIntent(open)
            .apply {
                if (paused) {
                    val resume = PendingIntent.getService(service, 0,
                        Intent(service, VoiceRuntimeService::class.java).setAction(RESUME),
                        PendingIntent.FLAG_IMMUTABLE)
                    addAction(Notification.Action.Builder(null, "恢复监听", resume).build())
                }
            }
            .addAction(Notification.Action.Builder(null, "停止监听", stop).build()).build()
    }

    fun update(paused: Boolean, message: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.notify(ID, notification(paused, message))
    }

    companion object {
        const val ID = 41
        private const val CHANNEL = "voice_wake"
    }
}
