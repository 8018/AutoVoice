package com.autovoice.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.*
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal fun Context.isAssistant() = VoiceInteractionService.isActiveService(
    this, ComponentName(this, AssistantService::class.java)
)

private fun Context.unlocked() =
    getSystemService(PowerManager::class.java)!!.isInteractive &&
        !getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked

internal fun Context.canListen() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && unlocked() &&
        getSystemService(AudioManager::class.java)!!.let {
            !it.isMicrophoneMute && it.mode != AudioManager.MODE_IN_CALL && it.mode != AudioManager.MODE_IN_COMMUNICATION
        }

internal class RuntimeBinding(private val connected: (VoiceRuntimeService?) -> Unit) : ServiceConnection {
    private var bound = false
    fun bind(context: Context) {
        if (!bound) bound = context.bindService(Intent(context, VoiceRuntimeService::class.java), this, Context.BIND_AUTO_CREATE)
    }
    fun release(context: Context) {
        if (bound) context.unbindService(this)
        bound = false
        connected(null)
    }
    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (bound) connected((service as VoiceRuntimeService.LocalBinder).runtime)
    }
    override fun onServiceDisconnected(name: ComponentName) = connected(null)
}

/** The page and system window borrow the same engine. Only explicit wake monitoring starts a service. */
class VoiceRuntimeService : Service() {
    inner class LocalBinder : Binder() { val runtime get() = this@VoiceRuntimeService }
    private val store = ViewModelStore()
    internal val model by lazy {
        ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(application))[MainViewModel::class.java]
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val monitoring = MutableStateFlow(false)
    internal val message = MutableStateFlow("")
    private var capturing = false
    private var reading = false
    private var page = false
    private var window: (() -> Unit)? = null
    private var watchdog: Job? = null
    private var opening: Job? = null
    private var paused = false
    private var pausedAt = 0L
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (monitoring.value) Log.i(TAG, "screen event=${intent.action} unlocked=${unlocked()} paused=$paused")
            checkMonitoring(screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
        }
    }

    override fun onBind(intent: Intent) = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        model.onKeyword = {
            if (window != null && monitoring.value) model.dismissVisibleGuide()
            if (monitoring.value && !paused && window == null && canListen()) {
                openWakeWindow()
            }
        }
        scope.launch {
            model.uiState.collect {
                if (reading != it.travelGuide.visible) {
                    reading = it.travelGuide.visible
                    if (reading && window != null && !monitoring.value) model.pauseGuideCapture()
                }
                if (paused) return@collect
                if (capturing && !unlocked()) {
                    checkMonitoring()
                    return@collect
                }
                if (capturing && (monitoring.value || window != null) &&
                    it.componentHealth.components["capture"]?.health == com.autovoice.voicecore.health.Health.UNAVAILABLE) {
                    suspendAll()
                    message.value = "麦克风暂不可用，监听已停止"
                }
                if (monitoring.value && it.wakeError != null && !it.recording && !it.wakeListening) {
                    stopMonitoring("唤醒不可用，请检查引擎授权")
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(1000)
                // Some ROMs deliver USER_PRESENT before keyguard state settles.
                checkMonitoring()
            }
        }
    }

    private fun openWakeWindow() {
        if (opening?.isActive == true) return
        opening = scope.launch {
            val eligible = { monitoring.value && !paused && window == null && canListen() && isAssistant() }
            val submitted = requestWakeWindow(eligible, { AssistantService.invokeWindow() })
            if (submitted) delay(5000)
            if (!eligible()) return@launch
            // Do not turn a window failure into a user request to stop background wake.
            // End only this dialogue so that the next keyword gets a fresh attempt.
            Log.w(TAG, "assistant window unavailable submitted=$submitted")
            model.endAssistantInput()
            message.value = if (submitted) "助手窗口未显示，仍在监听，请重试"
                else "系统助手连接中断，仍在监听。请在默认助手管理中重新选择小麦"
            updateNotice()
        }
    }

    internal fun setPage(visible: Boolean) {
        page = visible
        if (paused) checkMonitoring()
        reconcile()
    }

    internal fun attachWindow(close: () -> Unit) {
        if (paused) checkMonitoring()
        opening?.cancel()
        if (monitoring.value && message.value.isNotBlank()) {
            message.value = ""
            updateNotice()
        }
        Log.i(TAG, "assistant window attached monitoring=${monitoring.value}")
        if (reading && !monitoring.value) model.onForeground()
        window = close
        reconcile()
    }

    internal fun detachWindow(close: () -> Unit) {
        if (window !== close) return
        window = null
        model.endAssistantInput()
        reconcile()
    }

    private fun reconcile() {
        val wanted = !paused && (page || monitoring.value || window != null) && canListen()
        if (capturing == wanted) return
        capturing = wanted
        if (wanted) model.onForeground() else model.onBackground()
    }

    private fun checkMonitoring(screenOff: Boolean = false) {
        if (!monitoring.value) {
            if (capturing && (screenOff || !canListen() || (window != null && !isAssistant()))) suspendAll()
            return
        }
        val permitted = isAssistant() && notificationsEnabled() &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when (wakeTransition(paused, permitted, !screenOff && unlocked(), canListen())) {
            WakeTransition.STOP -> suspendAll()
            WakeTransition.PAUSE -> {
                paused = true
                pausedAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "wake paused for screen lock")
                opening?.cancel()
                watchdog?.cancel()
                clearInteraction()
                reconcile()
                updateNotice()
            }
            WakeTransition.RESUME -> {
                paused = false
                Log.i(TAG, "wake resume requested after ${SystemClock.elapsedRealtime() - pausedAt} ms")
                reconcile()
                updateNotice()
                watchStartup()
            }
            WakeTransition.NONE -> Unit
        }
    }

    private fun clearInteraction() {
        page = false
        window?.invoke()
        window = null
        if (capturing) model.endAssistantInput()
    }

    private fun suspendAll() {
        clearInteraction()
        stopMonitoring("监听已暂停")
    }

    private fun notificationsEnabled(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)!!
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == RESUME) {
            // A stale notification action must never opt the user back into monitoring.
            if (!monitoring.value) stopSelf(startId) else checkMonitoring()
            return START_NOT_STICKY
        }
        if (intent?.action != START) {
            suspendAll()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "后台语音唤醒", NotificationManager.IMPORTANCE_LOW))
        if (!isAssistant() || !canListen() || !notificationsEnabled()) {
            stopMonitoring("请确认默认助手、录音和通知权限，并在解锁后重试")
            return START_NOT_STICKY
        }
        paused = false
        message.value = ""
        try {
            startForeground(41, notification())
        } catch (error: RuntimeException) {
            stopMonitoring("系统拒绝开启后台录音，请回到应用重试")
            return START_NOT_STICKY
        }
        monitoring.value = true
        Log.i(TAG, "wake monitoring started")
        reconcile()
        watchStartup()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("小麦 · 后台唤醒").setOnlyAlertOnce(true)
            .setContentText(if (paused) "麦克风已暂停，解锁后可恢复监听" else message.value.ifBlank { "正在使用麦克风检测「小麦小麦」或「你好麦麦」" })
            .setOngoing(true).setContentIntent(open)
            .apply {
                if (paused) {
                    val resume = PendingIntent.getService(this@VoiceRuntimeService, 0,
                        Intent(this@VoiceRuntimeService, VoiceRuntimeService::class.java).setAction(RESUME),
                        PendingIntent.FLAG_IMMUTABLE)
                    addAction(Notification.Action.Builder(null, "恢复监听", resume).build())
                }
            }
            .addAction(Notification.Action.Builder(null, "停止监听", stop).build()).build()
    }

    private fun updateNotice() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        getSystemService(NotificationManager::class.java)!!.notify(41, notification())
    }

    private fun watchStartup() {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(30_000)
            if (!monitoring.value || paused || !unlocked()) return@launch
            val state = model.uiState.value
            if (!state.wakeListening && !state.recording && window == null) stopMonitoring("唤醒未就绪，请检查语音引擎")
        }
    }

    internal fun stopMonitoring(reason: String = "") {
        Log.i(TAG, "wake monitoring stopped reason=$reason")
        watchdog?.cancel()
        opening?.cancel()
        monitoring.value = false
        paused = false
        if (reading && window != null) model.pauseGuideCapture()
        message.value = reason
        reconcile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(screen)
        scope.cancel()
        model.onKeyword = null
        if (capturing) model.onBackground()
        store.clear()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoVoiceWake"
        private const val RESUME = "com.autovoice.RESUME_LISTENING"
        const val START = "com.autovoice.START_LISTENING"
        const val STOP = "com.autovoice.STOP_LISTENING"
        private const val CHANNEL = "voice_wake"
    }
}
