package com.autovoice.voiceengine.android

import com.autovoice.voiceengine.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicLong

internal interface EngineRuntime : EngineSessionControl, CaptureControl, AutoCloseable {
    suspend fun shutdown() = close()
    val availability: EngineAvailability
    fun startRecording(): EngineCommandResult
    fun stopRecording(): EngineCommandResult
    fun setWeakNetwork(enabled: Boolean)
    fun onForeground()
    fun isCurrentRealtimeOutput(generation: Long): Boolean
}

internal class DefaultVoiceEngine(
    private val open: suspend (EngineConfig, EngineEvents, (EngineAvailability) -> Unit) -> EngineRuntime,
) : VoiceEngine {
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
                capture.value = opened.captureState.value
                captureObservation = scope.launch { opened.captureState.collect { capture.value = it } }
                events.initialized { opened.availability }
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
                    synchronized(lock) { runtime.also { runtime = null } }?.shutdown()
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
                try { it.stopRecognition(0) } finally { it.stopRecording() }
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
    override val recognitionEnabled get() = useRuntime(false) { it.recognitionEnabled }
    override fun startRecording() = command { it.startRecording() }
    override fun stopRecording() = command(allowFailed = true) { it.stopRecording() }
    override fun startRecognition(doa: Int) = command {
        val available = events.snapshot.availability
        when {
            doa != MONO_INPUT_ZONE -> EngineCommandResult.Rejected("unsupported_zone")
            !available.localReady && !available.cloudReady -> EngineCommandResult.Rejected("recognition_unavailable")
            else -> it.startRecognition(doa)
        }
    }
    override fun stopRecognition(doa: Int) = command(allowFailed = true) {
        if (doa == 0 || doa == MONO_INPUT_ZONE) it.stopRecognition(doa) else EngineCommandResult.Rejected("unsupported_zone")
    }
    override fun submitText(requestId: String, text: String) = useRuntime(TextSubmission.NO_ROUTE) { it.submitText(requestId, text) }
    override fun finalizeTextInput(requestId: String) = useRuntime(false) { it.finalizeTextInput(requestId) }
    override fun confirmTurn(recordId: String) = useRuntime(Unit) { it.confirmTurn(recordId) }
    override fun releaseReplyText(recordId: String) = useRuntime(Unit) { it.releaseReplyText(recordId) }
    override fun onForeground() = useRuntime(Unit) { it.onForeground() }
    override fun setWeakNetwork(enabled: Boolean) = useRuntime(Unit) { it.setWeakNetwork(enabled) }
    override fun isCurrentRealtimeOutput(generation: Long) = useRuntime(false) { it.isCurrentRealtimeOutput(generation) }
    override fun startManualInput(doa: Int) = useRuntime(Unit) { it.startManualInput(doa) }
    override fun finishManualInput() = useRuntime(Unit) { it.finishManualInput() }
    override fun cancelManualInput() = useRuntime(Unit) { it.cancelManualInput() }
    override fun setRoute(route: MicrophoneRoute) = useRuntime(Unit) { it.setRoute(route) }
    override fun setRealtimeInput(enabled: Boolean, doa: Int) = useRuntime(false) { it.setRealtimeInput(enabled, doa) }
    override fun setPlaybackSpeaking(speaking: Boolean) = useRuntime(Unit) { it.setPlaybackSpeaking(speaking) }
    override fun permissionChanged(granted: Boolean) = useRuntime(Unit) { it.permissionChanged(granted) }
    override fun registerInitializationListener(listener: InitializationListener) = events.listen(listener)
    override fun registerRecognitionListener(listener: RecognitionListener) = events.listen(listener)
    override fun registerSemanticListener(listener: SemanticListener) = events.listen(listener)

    private companion object { val nextGeneration = AtomicLong() }
}
