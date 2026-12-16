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
import androidx.lifecycle.ViewModelStoreOwner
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
class VoiceRuntimeService : Service(), ViewModelStoreOwner {
    inner class LocalBinder : Binder() { val runtime get() = this@VoiceRuntimeService }
    override val viewModelStore = ViewModelStore()
    internal val model by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))[MainViewModel::class.java]
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notice by lazy { WakeNotification(this) }
    private val controller by lazy {
        WakeMonitoringController(
            scope, AndroidListeningEnvironment(this, notice),
            WakeInput(model.uiState, model::onForeground, model::onBackground, model::endAssistantInput,
                model::pauseGuideCapture, model::dismissVisibleGuide),
            updateNotice = notice::update,
            stopForeground = {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            },
            log = { Log.i(TAG, it) },
            record = journal::record,
            cancelUnlock = { unlockChecks?.cancel() },
            warn = { Log.w(TAG, it) },
            elapsedMs = SystemClock::elapsedRealtime,
        )
    }
    internal val monitoring get() = controller.monitoring
    internal val message get() = controller.message

    internal val pauseReason get() = controller.pauseReason
    private var unlockChecks: Job? = null
    private val journal by lazy { WakeJournal(this) }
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
                controller.checkMonitoring()
                unlockChecks?.cancel()
                // Display ON can precede both interactive state and keyguard dismissal.
                if (state == Display.STATE_ON && controller.paused) unlockChecks = scope.launch {
                    repeat(8) {
                        delay(250)
                        if (!monitoring.value || !controller.paused) return@launch
                        controller.checkMonitoring()
                    }
                }
            }
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (monitoring.value) journal.record("event=${intent.action} unlocked=${unlocked()} paused=${controller.paused}")
            controller.checkMonitoring(screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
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
                    controller.checkMonitoring()
                }
            }
        }
        model.onKeyword = controller::onKeyword
        controller.observe()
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
                        controller.checkMonitoring()
                    } finally {
                        pending.set(false)
                    }
                }
            }
        }
    }

    internal fun setPage(visible: Boolean) = controller.setPage(visible)
    internal fun attachWindow(close: () -> Unit) = controller.attachWindow(close)
    internal fun detachWindow(close: () -> Unit) = controller.detachWindow(close)
    internal fun stopMonitoring(reason: String = "") = controller.stopMonitoring(reason)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == RESUME) {
            // A stale notification action must never opt the user back into monitoring.
            if (!monitoring.value) stopSelf(startId) else controller.checkMonitoring()
            return START_NOT_STICKY
        }
        if (intent?.action != START) {
            controller.suspendAll()
            return START_NOT_STICKY
        }
        notice.createChannel()
        if (!isAssistant() || !canListen() || !notice.enabled()) {
            stopMonitoring("请确认默认助手、录音和通知权限，并在解锁后重试")
            return START_NOT_STICKY
        }
        controller.prepareStart()
        try {
            startForeground(WakeNotification.ID, notice.notification(false, ""))
        } catch (error: RuntimeException) {
            stopMonitoring("系统拒绝开启后台录音，请回到应用重试")
            return START_NOT_STICKY
        }
        controller.started()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(displayListener)
        unregisterReceiver(screen)
        scope.cancel()
        model.onKeyword = null
        controller.destroy()
        viewModelStore.clear()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoVoiceWake"
        internal const val RESUME = "com.autovoice.RESUME_LISTENING"
        const val START = "com.autovoice.START_LISTENING"
        const val STOP = "com.autovoice.STOP_LISTENING"
    }
}

private class AndroidListeningEnvironment(
    private val context: Context,
    private val notice: WakeNotification,
) : ListeningEnvironment {
    override fun screenReason() = context.screenBlock()
    override fun audioReason() = context.audioBlock()
    override fun unlocked() = context.unlocked()
    override fun canListen() = context.canListen()
    override fun isAssistant() = context.isAssistant()
    override fun allowed() = isAssistant() && notice.enabled() &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override fun invokeWindow() = AssistantService.invokeWindow()
}
