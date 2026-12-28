package com.autovoice.app

import com.autovoice.app.presentation.DemoMode
import com.autovoice.app.presentation.UiState
import com.autovoice.dm.dialog.DialogueSnapshot
import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.health.*
import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes engine generations. Invalidate callbacks synchronously before suspending for cleanup. */
internal class VoiceSessionManager(
    private val scope: CoroutineScope,
    private val sessionFactory: VoiceSessionFactory,
    private val healthRegistry: ComponentStatusRegistry,
    private val modes: ModeRepository,
    private val _uiState: MutableStateFlow<UiState>,
    private val readConfiguration: (DemoMode) -> DemoConfig,
    private val request: (DemoConfig, ChannelComponentReporting) -> SessionRequest,
    private val callbacks: (() -> Boolean) -> SessionCallbacks,
    private val beforeSwitch: () -> Unit,
    private val beforeClose: () -> Unit,
    private val onConnected: (DialogueSnapshot) -> Unit,
    private val onRecognition: (RecognitionEvent) -> Unit,
    private val onClosed: () -> Unit,
) {
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modeLock = Mutex()
    private var reporting: ChannelComponentReporting? = null
    @Volatile var session: VoiceSession? = null
        private set
    private var observations: Job? = null
    private var initializationListener: Registration? = null
    private var inputListener: Registration? = null
    private var capture = CaptureState()
    private var cloudRouteEnabled = false
    @Volatile private var requestedMode: DemoMode? = null
    @Volatile private var generation = 0L
    private var cleared = false

    init {
        scope.launch {
            healthRegistry.snapshot.collect { health ->
                _uiState.update { VoiceUiReducer.projectHealthAndCapture(it, health, capture, cloudRouteEnabled) }
            }
        }
    }

    fun setMode(mode: DemoMode) {
        if (requestedMode == mode && (_uiState.value.assemblyReady || session == null && modeLock.isLocked)) return
        requestedMode = mode
        scope.launch {
            modeLock.withLock {
                if (requestedMode != mode || cleared) return@withLock
                if (session != null && _uiState.value.mode == mode && _uiState.value.assemblyReady) return@withLock
                beforeSwitch()
                session?.cancelManualInput()
                ++generation
                closeSession()
                capture = CaptureState()
                _uiState.update { it.copy(mode = mode, assemblyReady = false, engineReady = false, recording = false,
                    chatMode = false, wakeListening = false, openMicBargeInAvailable = false) }
                val channelId = BuildConfig.FLAVOR
                val health = ChannelComponentReporting(healthRegistry, channelId, healthRegistry.beginGeneration(channelId))
                reporting = health
                health.registerDefaults()
                val config = health.readConfig { readConfiguration(mode) } ?: return@withLock
                cloudRouteEnabled = config.cloud.enabled
                if (!cloudRouteEnabled) health.disabled("cloud")
                health.preparePlayback()
                val owner = generation
                fun current() = generation == owner && requestedMode == mode
                fun updateUi(change: (UiState) -> UiState) {
                    _uiState.update { state -> if (current()) change(state) else state }
                }
                try {
                    val next = sessionFactory.create(request(config, health), callbacks(::current))
                    session = next
                    if (!current() || cleared || requestedMode != mode) {
                        closeSession()
                        return@withLock
                    }
                    observe(next, ::current)
                    next.setInputZone(_uiState.value.simulatedDoa)
                    next.setWeakNetwork(_uiState.value.weakNetwork)
                    onConnected(next.snapshot.value)
                    modes.save(mode)
                    updateUi { it.copy(capabilities = VoiceUiReducer.capabilities(
                        it.mode, healthRegistry.snapshot.value, capture, cloudRouteEnabled,
                    )) }
                } catch (failure: Throwable) {
                    ++generation
                    closeSession(releaseHealth = false)
                    _uiState.update { it.copy(assemblyReady = false, engineReady = false) }
                    failure.rethrowCancellationOrFatal()
                    val reporter = health.reporter("config")
                    reporter.report(reporter.start("create"), ComponentUpdate.failed(initializationError(failure, ErrorCode.CONFIG_INVALID)))
                }
            }
        }
    }

    private fun observe(next: VoiceSession, current: () -> Boolean) {
        initializationListener = next.registerInitializationListener { snapshot ->
            _uiState.update { state ->
                if (!current()) state else state.copy(
                    assemblyReady = snapshot.lifecycle == EngineLifecycle.INITIALIZED,
                    engineReady = snapshot.ready,
                )
            }
        }
        inputListener = next.registerRecognitionListener { event ->
            if (event.value is RecognitionEvent.Wake || event.value is RecognitionEvent.Audio) {
                scope.launch { if (current()) onRecognition(event.value) }
            }
        }
        observations = scope.launch {
            launch { next.playbackSpeaking.collect(next::setPlaybackSpeaking) }
            next.captureState.collect { state ->
                if (current()) {
                    capture = state
                    val health = healthRegistry.snapshot.value
                    _uiState.update { VoiceUiReducer.projectHealthAndCapture(it, health, state, cloudRouteEnabled) }
                }
            }
        }
    }

    private suspend fun closeSession(releaseHealth: Boolean = true) = withContext(NonCancellable) {
        beforeClose()
        inputListener?.unregister()
        inputListener = null
        initializationListener?.unregister()
        initializationListener = null
        observations?.cancel()
        observations = null
        val previous = session
        session = null
        onClosed()
        try {
            previous?.close()
        } finally {
            if (releaseHealth) {
                reporting?.let { healthRegistry.releaseGeneration(it.generation) }
                reporting = null
            }
        }
    }

    fun shutdown(beforeRelease: () -> Unit) {
        cleared = true
        ++generation
        beforeRelease()
        shutdownScope.launch {
            try {
                modeLock.withLock { closeSession() }
            } finally {
                shutdownScope.cancel()
            }
        }
    }
}
