package com.autovoice.app

import androidx.compose.ui.draw.drawWithContent

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.savedstate.*
import com.autovoice.app.ui.GuideReader
import com.autovoice.app.ui.ReplyBody
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.lang.ref.WeakReference

private const val KEYWORD = "autovoice.keyword"

class AssistantService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        current = WeakReference(this)
        readyGeneration.value++
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
    }
    override fun onShutdown() {
        if (current?.get() === this) current = null
        super.onShutdown()
    }
    companion object {
        internal val readyGeneration = kotlinx.coroutines.flow.MutableStateFlow(0L)
        private var current: WeakReference<AssistantService>? = null
        // Main-thread only. Suppressing the UI must not detach the active voice session.
        internal var suspendOverlay: (() -> (() -> Unit))? = null
        internal fun tryWindow() = invokeWindow(false)
        internal fun invokeWindow(keyword: Boolean = true): Boolean {
            val service = current?.get() ?: return false
            return runCatching { service.showSession(Bundle().apply { putBoolean(KEYWORD, keyword) }, 0) }.isSuccess
        }
    }
}

class AssistantSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantWindow(this)
}

private class AssistantWindow(private val host: Context) : VoiceInteractionSession(host),
    SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = saved.savedStateRegistry
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var runtime by mutableStateOf<VoiceRuntimeService?>(null)
    private var problem by mutableStateOf<String?>(null)
    private var shown by mutableStateOf(false)
    private var keyword = false
    private var input: Job? = null
    private val close: () -> Unit = { hide() }
    private var presentation = 0L
    private val suspendOverlay: () -> (() -> Unit) = {
        val owner = presentation
        setUiEnabled(false)
        val restore: () -> Unit = {
            if (shown && presentation == owner) setUiEnabled(true)
        }
        restore
    }

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        presentation++
        setUiEnabled(true)
    }
    private val binding = RuntimeBinding {
        runtime = it
        if (shown && it != null) begin(it)
    }

    override fun onCreate() {
        super.onCreate()
        saved.performAttach()
        saved.performRestore(null)
        lifecycle.currentState = Lifecycle.State.CREATED
    }

    override fun onCreateContentView(): View = ComposeView(host).apply {
        // WindowRecomposer resolves the lifecycle above the ComposeView.
        window?.window?.decorView?.apply {
            setViewTreeLifecycleOwner(this@AssistantWindow)
            setViewTreeSavedStateRegistryOwner(this@AssistantWindow)
        }
        setViewTreeLifecycleOwner(this@AssistantWindow)
        setViewTreeSavedStateRegistryOwner(this@AssistantWindow)
        setContent {
            if (shown) MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xff80e8cf))) {
                val model = runtime?.model
                LaunchedEffect(model) {
                    model?.dialogueExits?.first() ?: return@LaunchedEffect
                    if (shown && runtime?.model === model) close()
                }
                val state = model?.uiState?.collectAsState()?.value ?: UiState()
                val error = problem
                if (state.travelGuide.visible && error == null) {
                    GuideReader(state.travelGuide, close)
                    return@MaterialTheme
                }
                val phase = windowPhase(state, error)
                LaunchedEffect(phase, state.admittedTurn, state.documentComplete, state.navigationCandidates, state.navigationPanel) {
                    delay(phase.timeout ?: return@LaunchedEffect)
                    close()
                }
                Box(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), contentAlignment = Alignment.BottomStart) {
                    Box(Modifier.matchParentSize().clickable(onClick = close))
                    Column(Modifier.widthIn(max = 440.dp).fillMaxWidth()
                        .background(Color(0xfa14222b), RoundedCornerShape(26.dp)).padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("小麦  ·  " + phase.label, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
                            TextButton(onClick = close) { Text("关闭") }
                        }
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.lastRecognizedText?.takeIf { it.isNotBlank() }?.let { Text(it, color = Color.LightGray) }
                            if (state.navigationPanel != null && model != null && error == null) {
                                com.autovoice.app.ui.NavigationQuestion(state.navigationPanel, model)
                            } else ReplyBody(error ?: when (phase) {
                                WindowPhase.CHOOSE -> "去哪个？可以直接说序号"
                                WindowPhase.LISTEN -> "我在听，请说"
                                WindowPhase.INPUT -> "正在聆听…"
                                else -> state.lastReplyText ?: phase.label
                            }, state.documentTurn.takeIf { error == null && phase !in listOf(WindowPhase.CHOOSE,
                                WindowPhase.LISTEN, WindowPhase.INPUT) }, state.documentComplete, state.revealClaim, Color.White)
                            val drawn = androidx.compose.runtime.remember(state.navigation.originTurnId, state.navigation.candidateVersion) {
                                java.util.concurrent.atomic.AtomicBoolean()
                            }
                            state.navigationCandidates.forEachIndexed { i, item ->
                                FilledTonalButton(modifier = androidx.compose.ui.Modifier.drawWithContent {
                                    drawContent()
                                    if (i == 0 && drawn.compareAndSet(false, true)) model?.candidatesDrawn(state.navigation)
                                }, onClick = { model?.selectNavigationCandidate(state.navigation, item) }) {
                                    Text("${i+1}  ${item.poiname}  ${item.address}")
                                }
                            }
                            if (state.recording) TextButton(onClick = { model?.finishManualInput() }) { Text("说完了") }
                            else if (error == null && state.engineReady && phase in listOf(WindowPhase.DONE, WindowPhase.SPEAK, WindowPhase.FOLLOW_UP)) {
                                TextButton(onClick = { runtime?.let { keyword = false; begin(it) } }) { Text("继续说") }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        lifecycle.currentState = Lifecycle.State.RESUMED
        shown = true
        AssistantService.suspendOverlay = suspendOverlay
        problem = null
        keyword = args?.getBoolean(KEYWORD) == true
        if (!host.canListen() || !host.isAssistant()) {
            problem = "请解锁并在 AutoVoice 中确认录音权限和默认助手"
            return
        }
        runtime?.let { begin(it) } ?: binding.bind(host)
    }

    private fun begin(service: VoiceRuntimeService) {
        input?.cancel()
        service.model.dismissVisibleGuide()
        service.attachWindow(close)
        if (keyword) {
            if (!service.monitoring.value) close()
            return
        }
        input = scope.launch {
            val ready = withTimeoutOrNull(15_000) { service.model.uiState.first { it.engineReady } }
            if (ready == null || !host.canListen() || !service.model.startAssistantInput()) {
                problem = "麦克风或引擎未就绪，请在 AutoVoice 中检查"
            }
        }
    }

    private fun release() {
        shown = false
        if (AssistantService.suspendOverlay === suspendOverlay) AssistantService.suspendOverlay = null
        input?.cancel()
        runtime?.model?.dismissVisibleGuide()
        runtime?.model?.dismissNews()
        runtime?.detachWindow(close)
        binding.release(host)
    }

    override fun onHide() {
        release()
        lifecycle.currentState = Lifecycle.State.CREATED
        super.onHide()
    }

    override fun onLockscreenShown() = hide()
    override fun onBackPressed() = hide()
    override fun onDestroy() {
        release()
        scope.cancel()
        lifecycle.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }
}

internal enum class WindowPhase(val label: String, val timeout: Long?) {
    INPUT("语音输入", 60_000),
    INIT("正在准备", 16_000), LISTEN("正在听", 8_000), THINK("正在处理", 30_000),
    EXECUTE("执行中", 30_000), CHOOSE("等你选择", 15_000), SPEAK("正在回复", null),
    FOLLOW_UP("可以继续说", null), EXPIRED("已完成", 0L),
    DONE("已完成", 10_000), ERROR("暂不可用", 5_000)
}

internal fun windowPhase(state: UiState, error: String?): WindowPhase = when {
    error != null -> WindowPhase.ERROR
    state.sessionState == VoiceUiPhase.SPEAKING -> WindowPhase.SPEAK
    state.navigationCandidates.isNotEmpty() || state.navigationPanel != null -> WindowPhase.CHOOSE
    state.recording && state.speechDetected -> WindowPhase.INPUT
    state.recording -> WindowPhase.LISTEN
    state.sessionState == VoiceUiPhase.EXECUTING -> WindowPhase.EXECUTE
    state.cloudPending || state.sessionState == VoiceUiPhase.UNDERSTANDING -> WindowPhase.THINK
    state.followUp == FollowUpPhase.LISTENING -> WindowPhase.FOLLOW_UP
    state.followUp == FollowUpPhase.ENDED -> WindowPhase.EXPIRED
    state.lastReplyText != null -> WindowPhase.DONE
    else -> WindowPhase.INIT
}
