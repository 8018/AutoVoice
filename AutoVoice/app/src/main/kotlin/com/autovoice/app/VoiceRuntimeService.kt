package com.autovoice.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.*
import android.service.voice.VoiceInteractionService
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal fun Context.isAssistant() = VoiceInteractionService.isActiveService(
    this, ComponentName(this, AssistantService::class.java)
)

internal fun Context.canListen() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        !getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked &&
        getSystemService(PowerManager::class.java)!!.isInteractive &&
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
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = suspendAll()
    }

    override fun onBind(intent: Intent) = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF))
        model.onKeyword = {
            if (window != null && monitoring.value) model.dismissVisibleGuide()
            if (monitoring.value && window == null && canListen()) {
                if (!AssistantService.invokeWindow()) {
                    stopMonitoring("无法打开助手，请重新设置默认助手")
                } else {
                    opening?.cancel()
                    opening = scope.launch {
                        delay(5000)
                        if (window == null && monitoring.value) stopMonitoring("系统未显示助手窗口，已停止监听")
                    }
                }
            }
        }
        scope.launch {
            model.uiState.collect {
                if (reading != it.travelGuide.visible) {
                    reading = it.travelGuide.visible
                    if (reading && window != null && !monitoring.value) model.pauseGuideCapture()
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
                if (capturing && (!canListen() || ((monitoring.value || window != null) && !isAssistant()))) {
                    suspendAll()
                } else if (monitoring.value && !notificationsEnabled()) stopMonitoring("请允许唤醒通知")
            }
        }
    }

    internal fun setPage(visible: Boolean) {
        page = visible
        reconcile()
    }

    internal fun attachWindow(close: () -> Unit) {
        opening?.cancel()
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
        val wanted = (page || monitoring.value || window != null) && canListen()
        if (capturing == wanted) return
        capturing = wanted
        if (wanted) model.onForeground() else model.onBackground()
    }

    private fun suspendAll() {
        page = false
        window?.invoke()
        window = null
        if (capturing) model.endAssistantInput()
        stopMonitoring("监听已暂停")
    }

    private fun notificationsEnabled(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)!!
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("飞飞 · 后台唤醒").setContentText("正在使用麦克风检测「你好飞飞」")
            .setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "停止监听", stop).build()).build()
        try {
            startForeground(41, notice)
        } catch (error: RuntimeException) {
            stopMonitoring("系统拒绝开启后台录音，请回到应用重试")
            return START_NOT_STICKY
        }
        monitoring.value = true
        message.value = ""
        reconcile()
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(30_000)
            val state = model.uiState.value
            if (!state.wakeListening && !state.recording && window == null) stopMonitoring("唤醒未就绪，请检查语音引擎")
        }
        return START_NOT_STICKY
    }

    internal fun stopMonitoring(reason: String = "") {
        watchdog?.cancel()
        opening?.cancel()
        monitoring.value = false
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
        const val START = "com.autovoice.START_LISTENING"
        const val STOP = "com.autovoice.STOP_LISTENING"
        private const val CHANNEL = "voice_wake"
    }
}
