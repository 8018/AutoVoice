package com.autovoice.app

import com.autovoice.app.presentation.UiState
import com.autovoice.app.presentation.VoiceUiPhase
import com.autovoice.voicecore.health.Health
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal interface ListeningEnvironment {
    fun screenReason(): String? = if (unlocked()) null else "屏幕未唤醒"
    fun audioReason(): String? = if (canListen()) null else "麦克风不可用"
    fun unlocked(): Boolean
    fun allowed(): Boolean
    fun canListen(): Boolean
    fun isAssistant(): Boolean
    fun invokeWindow(): Boolean
}

internal class WakeInput(
    val uiState: StateFlow<UiState>,
    val onForeground: () -> Unit,
    val onBackground: () -> Unit,
    val endAssistantInput: () -> Unit,
    val pauseGuideCapture: () -> Unit,
    val dismissVisibleGuide: () -> Unit,
)

/** All events run on the service's main scope. A paused monitor still owns the foreground notification. */
internal class WakeMonitoringController(
    private val scope: CoroutineScope,
    private val environment: ListeningEnvironment,
    private val model: WakeInput,
    private val updateNotice: (Boolean, String) -> Unit,
    private val stopForeground: () -> Unit,
    private val log: (String) -> Unit = {},
    private val record: (String) -> Unit = log,
    private val cancelUnlock: () -> Unit = {},
    private val warn: (String) -> Unit = log,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    internal val monitoring = MutableStateFlow(false)
    internal val message = MutableStateFlow("")
    private var capturing = false
    private var reading = false
    private var page = false
    private var window: (() -> Unit)? = null
    private var watchdog: Job? = null
    private var opening: Job? = null
    var paused = false
        private set
    private var pausedAt = 0L

    private var awaitingWakeSince: Long? = null
    internal val pauseReason = MutableStateFlow<String?>(null)
    private val health = WakeHealth()

    fun onKeyword() {
        if (window != null && monitoring.value) model.dismissVisibleGuide()
        if (monitoring.value && !paused && window == null && environment.canListen()) openWakeWindow()
    }

    fun observe() {
        scope.launch {
            model.uiState.collect {
                if (reading != it.travelGuide.visible) {
                    reading = it.travelGuide.visible
                    if (reading && window != null && !monitoring.value) model.pauseGuideCapture()
                }
                if (paused) return@collect
                if (monitoring.value && it.wakeListening) {
                    awaitingWakeSince?.let { start ->
                        record("keyword ready afterMs=${elapsedMs() - start}")
                        awaitingWakeSince = null
                    }
                }
                if (capturing && !environment.unlocked()) {
                    checkMonitoring()
                    return@collect
                }
                if (capturing && (monitoring.value || window != null) &&
                    it.componentHealth.components["capture"]?.health == Health.UNAVAILABLE) {
                    suspendAll()
                    message.value = "麦克风暂不可用，监听已停止"
                }
                if (monitoring.value && it.wakeError != null && !it.recording && !it.wakeListening) {
                    stopMonitoring("唤醒不可用，请检查引擎授权")
                }
            }
        }
    }

    private fun openWakeWindow() {
        if (opening?.isActive == true) return
        opening = scope.launch {
            val eligible = { monitoring.value && !paused && window == null && environment.canListen() && environment.isAssistant() }
            val submitted = requestWakeWindow(eligible, environment::invokeWindow)
            if (submitted) delay(5000)
            if (!eligible()) return@launch
            // Do not turn a window failure into a user request to stop background wake.
            // End only this dialogue so that the next keyword gets a fresh attempt.
            warn("assistant window unavailable submitted=$submitted")
            model.endAssistantInput()
            message.value = if (submitted) "助手窗口未显示，仍在监听，请重试"
                else "系统助手连接中断，仍在监听。请在默认助手管理中重新选择小麦"
            updateNotice(paused, message.value)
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
            updateNotice(paused, message.value)
        }
        log("assistant window attached monitoring=${monitoring.value}")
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
        val wanted = !paused && (page || monitoring.value || window != null) && environment.canListen()
        if (capturing == wanted) return
        capturing = wanted
        if (wanted) model.onForeground() else model.onBackground()
    }

    fun checkMonitoring(screenOff: Boolean = false) {
        if (!monitoring.value) {
            if (capturing && (screenOff || !environment.canListen() || (window != null && !environment.isAssistant()))) suspendAll()
            return
        }
        val permitted = environment.allowed()
        val screenReason = if (screenOff) "屏幕已关闭" else environment.screenReason()
        val reason = screenReason ?: environment.audioReason()
        when (wakeTransition(paused, permitted, screenReason == null, reason == null, capturing)) {
            WakeTransition.STOP -> {
                record("stop permitted=$permitted block=$reason")
                suspendAll()
            }
            WakeTransition.PAUSE -> {
                paused = true
                health.reset()
                pauseReason.value = reason
                pausedAt = elapsedMs()
                awaitingWakeSince = null
                record("wake paused reason=$reason")
                opening?.cancel()
                watchdog?.cancel()
                clearInteraction()
                reconcile()
                updateNotice(paused, message.value)
            }
            WakeTransition.RESUME -> {
                val now = elapsedMs()
                val elapsed = if (paused) now - pausedAt else 0L
                paused = false
                pauseReason.value = null
                health.reset()
                awaitingWakeSince = now
                record("wake resume requested after $elapsed ms")
                reconcile()
                updateNotice(paused, message.value)
                watchStartup()
            }
            WakeTransition.NONE -> if (paused) {
                if (pauseReason.value != reason) {
                    pauseReason.value = reason
                    record("waiting reason=$reason")
                    updateNotice(paused, message.value)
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
        when (health.check(elapsedMs(), state.wakeListening || state.recording)) {
            Recovery.WAIT -> Unit
            Recovery.RETRY -> {
                record("idle wake missing, retry capture")
                capturing = false
                model.onBackground()
                if (monitoring.value && !paused && environment.allowed()) reconcile()
            }
            Recovery.STOP -> stopMonitoring("唤醒未恢复，请检查语音引擎并重新开启")
        }
    }

    private fun clearInteraction() {
        page = false
        val closing = window
        window = null
        closing?.invoke()
        if (capturing) model.endAssistantInput()
    }

    fun suspendAll() {
        clearInteraction()
        stopMonitoring("监听已暂停")
    }

    fun prepareStart() {
        paused = false
        pauseReason.value = null
        health.reset()
        message.value = ""
    }

    fun started() {
        monitoring.value = true
        awaitingWakeSince = elapsedMs()
        record("wake monitoring started")
        reconcile()
        watchStartup()
    }

    private fun watchStartup() {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(30_000)
            if (!monitoring.value || paused || !environment.unlocked()) return@launch
            val state = model.uiState.value
            if (!state.wakeListening && !state.recording && window == null) stopMonitoring("唤醒未就绪，请检查语音引擎")
        }
    }

    internal fun stopMonitoring(reason: String = "") {
        record("wake monitoring stopped reason=$reason")
        watchdog?.cancel()
        opening?.cancel()
        monitoring.value = false
        cancelUnlock()
        awaitingWakeSince = null
        paused = false
        pauseReason.value = null
        health.reset()
        if (reading && window != null) model.pauseGuideCapture()
        message.value = reason
        reconcile()
        stopForeground()
    }

    fun destroy() {
        if (capturing) model.onBackground()
    }
}
