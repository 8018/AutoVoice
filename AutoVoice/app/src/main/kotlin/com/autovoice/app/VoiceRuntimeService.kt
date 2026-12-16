package com.autovoice.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.media.AudioManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.os.*
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

internal fun Context.isAssistant() = VoiceInteractionService.isActiveService(
    this, ComponentName(this, AssistantService::class.java)
)

private fun Context.screenBlock(): String? = when {
    !getSystemService(PowerManager::class.java)!!.isInteractive -> "屏幕未唤醒"
    getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked -> "系统仍处于锁屏状态"
    else -> null
}

private fun Context.unlocked() = screenBlock() == null

private fun Context.audioBlock(): String? = getSystemService(AudioManager::class.java)!!.let {
    when {
        it.isMicrophoneMute -> "系统麦克风已静音"
        it.mode == AudioManager.MODE_IN_CALL || it.mode == AudioManager.MODE_IN_COMMUNICATION -> "系统处于通话模式"
        else -> null
    }
}

internal fun Context.canListen() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && unlocked() &&
        audioBlock() == null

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
    private var awaitingWakeSince: Long? = null
    private var unlockChecks: Job? = null
    internal val pauseReason = MutableStateFlow<String?>(null)
    private val journal by lazy { WakeJournal(this) }
    private val health = WakeHealth()
    private val displays by lazy { getSystemService(DisplayManager::class.java)!! }
    private val displayListener = object : DisplayManager.DisplayListener {
        private var last = Display.STATE_UNKNOWN
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            val state = displays.getDisplay(id)?.state ?: return
            if (last == state) return
            last = state
            if (monitoring.value) {
                journal.record("display=$state")
                checkMonitoring()
                unlockChecks?.cancel()
                // Display ON can precede both interactive state and keyguard dismissal.
                if (state == Display.STATE_ON && paused) unlockChecks = scope.launch {
                    repeat(8) {
                        delay(250)
                        if (!monitoring.value || !paused) return@launch
                        checkMonitoring()
                    }
                }
            }
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (monitoring.value) journal.record("event=${intent.action} unlocked=${unlocked()} paused=$paused")
            checkMonitoring(screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
        }
    }

    override fun onBind(intent: Intent) = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
        displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        scope.launch {
            AssistantService.readyGeneration.collect {
                if (monitoring.value) {
                    journal.record("assistant ready")
                    checkMonitoring()
                }
            }
        }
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
                if (monitoring.value && it.wakeListening) {
                    awaitingWakeSince?.let { start ->
                        journal.record("keyword ready afterMs=${SystemClock.elapsedRealtime() - start}")
                        awaitingWakeSince = null
                    }
                }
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
        // Sample on a worker even when the UI is busy. Keep at most one main-thread
        // reconciliation pending, and always re-read permissions and lock state there.
        scope.launch(Dispatchers.Default) {
            val pending = AtomicBoolean()
            var last = SystemClock.elapsedRealtime()
            var previous: String? = null
            while (isActive) {
                delay(1000)
                val now = SystemClock.elapsedRealtime()
                if (monitoring.value) {
                    val block = screenBlock() ?: audioBlock()
                    if (block != previous || now - last > 3000) {
                        journal.record("probe gapMs=${now - last} block=${block ?: "none"} charging=${getSystemService(BatteryManager::class.java)!!.isCharging}")
                    }
                    previous = block
                }
                last = now
                if (pending.compareAndSet(false, true)) scope.launch {
                    try {
                        val lag = SystemClock.elapsedRealtime() - now
                        if (monitoring.value && lag > 1000) journal.record("main delayMs=$lag")
                        checkMonitoring()
                    } finally {
                        pending.set(false)
                    }
                }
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
        val screenReason = if (screenOff) "屏幕已关闭" else screenBlock()
        val reason = screenReason ?: audioBlock()
        when (wakeTransition(paused, permitted, screenReason == null, reason == null, capturing)) {
            WakeTransition.STOP -> {
                journal.record("stop permitted=$permitted block=$reason")
                suspendAll()
            }
            WakeTransition.PAUSE -> {
                paused = true
                health.reset()
                pauseReason.value = reason
                pausedAt = SystemClock.elapsedRealtime()
                awaitingWakeSince = null
                journal.record("wake paused reason=$reason")
                opening?.cancel()
                watchdog?.cancel()
                clearInteraction()
                reconcile()
                updateNotice()
            }
            WakeTransition.RESUME -> {
                val now = SystemClock.elapsedRealtime()
                val elapsed = if (paused) now - pausedAt else 0L
                paused = false
                pauseReason.value = null
                health.reset()
                awaitingWakeSince = now
                journal.record("wake resume requested after $elapsed ms")
                reconcile()
                updateNotice()
                watchStartup()
            }
            WakeTransition.NONE -> if (paused) {
                if (pauseReason.value != reason) {
                    pauseReason.value = reason
                    journal.record("waiting reason=$reason")
                    updateNotice()
                }
            } else checkWakeHealth()
        }
    }

    private fun checkWakeHealth() {
        val state = model.uiState.value
        if (window != null || opening?.isActive == true || reading || state.chatMode ||
            !state.engineReady || state.sessionState != VoiceUiPhase.IDLE) {
            health.reset()
            return
        }
        when (health.check(SystemClock.elapsedRealtime(), state.wakeListening || state.recording)) {
            Recovery.WAIT -> Unit
            Recovery.RETRY -> {
                journal.record("idle wake missing, retry capture")
                capturing = false
                model.onBackground()
                if (monitoring.value && !paused && isAssistant() && notificationsEnabled()) reconcile()
            }
            Recovery.STOP -> stopMonitoring("唤醒未恢复，请检查语音引擎并重新开启")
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
        pauseReason.value = null
        health.reset()
        message.value = ""
        try {
            startForeground(41, notification())
        } catch (error: RuntimeException) {
            stopMonitoring("系统拒绝开启后台录音，请回到应用重试")
            return START_NOT_STICKY
        }
        monitoring.value = true
        awaitingWakeSince = SystemClock.elapsedRealtime()
        journal.record("wake monitoring started")
        reconcile()
        watchStartup()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("小麦 · 后台唤醒").setOnlyAlertOnce(true)
            .setContentText(if (paused) "麦克风已暂停，${pauseReason.value}" else message.value.ifBlank { "正在使用麦克风检测「小麦小麦」或「你好麦麦」" })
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
        journal.record("wake monitoring stopped reason=$reason")
        watchdog?.cancel()
        opening?.cancel()
        monitoring.value = false
        unlockChecks?.cancel()
        awaitingWakeSince = null
        paused = false
        pauseReason.value = null
        health.reset()
        if (reading && window != null) model.pauseGuideCapture()
        message.value = reason
        reconcile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(displayListener)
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
