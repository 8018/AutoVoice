package com.autovoice.app

import com.autovoice.app.presentation.routeSummaries
import com.autovoice.app.navigation.mapOverlay
import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.view.View
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.*
import androidx.savedstate.*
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
    private val close: () -> Unit = { hide() }
    private val controller = AssistantWindowController(scope, host::canListen, close) {
        problem = "麦克风或引擎未就绪，请在 AutoVoice 中检查"
    }
    private var presentation = 0L
    private var unregisterOverlay: (() -> Unit)? = null

    // Suppressing the UI must not detach the active voice session.
    private fun suspendOverlay(): () -> Unit {
        val owner = presentation
        setUiEnabled(false)
        return {
            if (shown && presentation == owner) setUiEnabled(true)
        }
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
            if (shown) com.autovoice.app.ui.AutoVoiceTheme(appDisplayOptions, darkTheme = true) {
                val model = runtime?.model
                LaunchedEffect(model) {
                    model?.dialogueExits?.first() ?: return@LaunchedEffect
                    if (shown && runtime?.model === model) close()
                }
                val state = model?.uiState?.collectAsState()?.value ?: initialUiState()
                AssistantScreen(
                    state, problem, close,
                    onFinish = { model?.finishManualInput() },
                    onContinue = { runtime?.let { keyword = false; begin(it) } },
                    navigation = if (model == null) null else { panel ->
                        com.autovoice.app.ui.NavigationQuestion(
                            panel, state.routeSummaries(panel), model::navigationDrawn, model::navigationClick,
                        )
                    },
                )
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        lifecycle.currentState = Lifecycle.State.RESUMED
        shown = true
        unregisterOverlay = mapOverlay.register(::suspendOverlay)
        problem = null
        keyword = args?.getBoolean(KEYWORD) == true
        if (!host.canListen() || !host.isAssistant()) {
            problem = "请解锁并在 AutoVoice 中确认录音权限和默认助手"
            return
        }
        runtime?.let { begin(it) } ?: binding.bind(host)
    }

    private fun begin(service: VoiceRuntimeService) {
        controller.cancel()
        service.model.dismissVisibleGuide()
        service.attachWindow(close)
        controller.begin(keyword, service.monitoring.value, service.model.uiState, service.model::startAssistantInput)
    }

    private fun release() {
        shown = false
        unregisterOverlay?.invoke()
        unregisterOverlay = null
        controller.cancel()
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
