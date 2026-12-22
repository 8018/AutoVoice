package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicLong

/** Resources owned by one initialization generation. */
internal class EngineRuntime(
    val capture: EngineCapture,
    val dialogue: EngineDialogueControl,
    val text: EngineTextControl,
    val availability: () -> EngineAvailability,
    val setWeakNetwork: (Boolean) -> Unit,
    val warmUp: () -> Unit,
    val isCurrentRealtimeOutput: (Long) -> Boolean,
    val shutdown: suspend () -> Unit,
)

internal class DefaultVoiceEngine(
    private val open: suspend (EngineConfig, EngineEvents, (EngineAvailability) -> Unit) -> EngineRuntime,
) : VoiceEngine, EngineDialoguePort, EngineAppControl {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = EngineEventDispatcher(nextGeneration.incrementAndGet(), ::stopFailedRuntime)
    private val lock = Any()
    private var config: EngineConfig? = null
    private var initialization: Deferred<EngineInitSnapshot>? = null
    private var closing: Deferred<Unit>? = null
    private var runtime: EngineRuntime? = null
    private var activeCommands = 0
    private val drained = CompletableDeferred<Unit>()
    private val capture = MutableStateFlow(CaptureState())
    private var captureObservation: Job? = null
    override val captureState: StateFlow<CaptureState> get() = capture

    override suspend fun initialize(config: EngineConfig): EngineInitSnapshot {
        val pending = synchronized(lock) {
            check(closing == null) { "Engine released" }
            check(this.config == null || this.config == config) { "Create a new engine to change configuration" }
            this.config = config
            initialization ?: scope.async(start = CoroutineStart.LAZY) { initializeRuntime(config) }
                .also { initialization = it }
        }
        pending.await()
        return events.snapshot
    }

    private suspend fun initializeRuntime(config: EngineConfig): EngineInitSnapshot {
        events.state(EngineInitSnapshot(events.generation, EngineLifecycle.INITIALIZING))
        return try {
            val opened = open(config, events) { availability -> events.availability(availability) }
            val publish = synchronized(lock) { runtime = opened; closing == null }
            if (publish) {
                publishCapture(opened.capture)
                captureObservation = scope.launch {
                    opened.capture.captureState.collect { publishCapture(opened.capture) }
                }
                events.initialized(opened.availability)
            }
            events.snapshot
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            events.state(EngineInitSnapshot(events.generation, EngineLifecycle.FAILED,
                EngineAvailability(issue = failure.message ?: failure.javaClass.simpleName)))
            events.snapshot
        }
    }

    override suspend fun release() {
        val pending = synchronized(lock) {
            closing ?: scope.async<Unit>(start = CoroutineStart.LAZY) {
                try {
                    initialization?.cancelAndJoin()
                    events.state(EngineInitSnapshot(events.generation, EngineLifecycle.RELEASING))
                    drained.await()
                    captureObservation?.cancelAndJoin()
                    val current = synchronized(lock) { runtime.also { runtime = null } }
                    if (current != null) current.shutdown()
                } finally {
                    capture.value = CaptureState()
                    events.state(EngineInitSnapshot(events.generation, EngineLifecycle.RELEASED))
                    events.close()
                }
            }.also { closing = it; if (activeCommands == 0) drained.complete(Unit) }
        }
        try { withContext(NonCancellable) { pending.await() } } finally { scope.cancel() }
    }

    private fun stopFailedRuntime() {
        scope.launch {
            useRuntime(Unit, allowFailed = true) {
                try { it.dialogue.stopRecognition(ALL_INPUT_ZONES) } finally { stopCapture(it.capture) }
                Unit
            }
        }
    }

    private fun <T> useRuntime(unavailable: T, allowFailed: Boolean = false, action: (EngineRuntime) -> T): T {
        val current = synchronized(lock) {
            val lifecycle = events.snapshot.lifecycle
            if (closing != null || lifecycle != EngineLifecycle.INITIALIZED && !(allowFailed && lifecycle == EngineLifecycle.FAILED)) return unavailable
            val available = runtime ?: return unavailable
            activeCommands++
            available
        }
        try { return action(current) } finally {
            synchronized(lock) { if (--activeCommands == 0 && closing != null) drained.complete(Unit) }
        }
    }

    private fun command(allowFailed: Boolean = false, action: (EngineRuntime) -> EngineCommandResult) =
        useRuntime<EngineCommandResult>(EngineCommandResult.Rejected(
            if (synchronized(lock) { closing != null }) "released" else "not_initialized"), allowFailed, action)
    override fun isReady() = synchronized(lock) { closing == null && events.snapshot.ready }
    override fun startRecording() = command { runtime ->
        val capture = runtime.capture
        synchronized(capture) {
            when {
                !capture.hasPermission -> {
                    capture.permissionChanged(false)
                    events.availability(runtime.availability())
                    EngineCommandResult.Rejected("microphone_permission_denied")
                }
                capture.recordingEnabled && capture.captureReady -> EngineCommandResult.AlreadyInState
                capture.startRecording() -> EngineCommandResult.Accepted
                else -> EngineCommandResult.Rejected("capture_unavailable")
            }
        }
    }

    private fun stopCapture(capture: EngineCapture) = synchronized(capture) {
        if (!capture.recordingEnabled) EngineCommandResult.AlreadyInState else {
            capture.stopRecording()
            EngineCommandResult.Accepted
        }
    }

    override fun stopRecording() = command(allowFailed = true) { stopCapture(it.capture) }

    private fun enableRecognition(doa: Int, enable: (EngineDialogueControl, Int) -> EngineCommandResult) = command {
        val available = events.snapshot.availability
        when {
            doa !in SUPPORTED_INPUT_ZONES -> EngineCommandResult.Rejected("unsupported_zone")
            !available.localReady && !available.cloudReady -> EngineCommandResult.Rejected("recognition_unavailable")
            else -> enable(it.dialogue, doa)
        }
    }
    override fun startRecognition(doa: Int) = enableRecognition(doa, EngineDialogueControl::startRecognition)
    override fun restartRecognitionForWake(doa: Int) = enableRecognition(doa, EngineDialogueControl::restartRecognitionForWake)
    override fun stopRecognition(doa: Int) = command(allowFailed = true) {
        if (doa == ALL_INPUT_ZONES || doa in SUPPORTED_INPUT_ZONES) it.dialogue.stopRecognition(doa)
        else EngineCommandResult.Rejected("unsupported_zone")
    }
    override fun reserveText(requestId: String, text: String) =
        useRuntime(TextSubmission.NO_ROUTE) { it.text.reserveText(requestId, text) }
    override fun commitText(requestId: String) = useRuntime(false) { it.text.commitText(requestId) }
    override fun cancelText(requestId: String) = useRuntime(false) { it.text.cancelText(requestId) }
    override fun confirmTurn(recordId: String) = useRuntime(Unit) { it.dialogue.confirmTurn(recordId) }
    override fun releaseReplyText(recordId: String) = useRuntime(Unit) { it.dialogue.releaseReplyText(recordId) }
    override fun onForeground() = useRuntime(Unit) { it.warmUp() }
    override fun setWeakNetwork(enabled: Boolean) = useRuntime(Unit) { it.setWeakNetwork(enabled) }
    override fun isCurrentRealtimeOutput(generation: Long) = useRuntime(false) { it.isCurrentRealtimeOutput(generation) }
    override fun startManualInput(doa: Int) = useRuntime(Unit) { it.capture.startManualInput(doa) }
    override fun startAssistantInput(doa: Int) = useRuntime(false) { it.capture.startAssistantInput(doa) }
    override fun finishManualInput() = useRuntime(Unit) { it.capture.finishManualInput() }
    override fun cancelManualInput() = useRuntime(Unit) { it.capture.cancelManualInput() }
    override fun setRoute(route: MicrophoneRoute) = useRuntime(Unit) { it.capture.setRoute(route) }
    // A delayed IO notification can describe a previous command or a partial microphone start.
    // Serialize sampling and publication, always reading the source at publication time.
    private fun publishCapture(source: EngineCapture) = synchronized(capture) {
        capture.value = source.captureState.value
    }

    override fun setRealtimeInput(enabled: Boolean, doa: Int) = useRuntime(false) { runtime ->
        val applied = runtime.capture.setRealtimeInput(enabled, doa)
        publishCapture(runtime.capture)
        applied
    }
    override fun setInputZone(doa: Int) = useRuntime(Unit) { it.capture.setInputZone(doa) }
    override fun setPlaybackSpeaking(speaking: Boolean) = useRuntime(Unit) { it.capture.setPlaybackSpeaking(speaking) }
    override fun permissionChanged(granted: Boolean) = useRuntime(Unit) { runtime ->
        synchronized(runtime.capture) {
            runtime.capture.permissionChanged(granted)
            events.availability(runtime.availability())
        }
    }
    override fun registerInitializationListener(listener: InitializationListener) = events.listen(listener)
    override fun registerRecognitionListener(listener: RecognitionListener) = events.listen(listener)
    override fun registerSemanticListener(listener: SemanticListener) = events.listen(listener)

    private companion object { val nextGeneration = AtomicLong() }
}
