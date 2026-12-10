package com.autovoice.voiceengine.api

import com.autovoice.voicecore.DemoConfig
import com.autovoice.voicecore.StreamingAudioReply

typealias EngineConfig = DemoConfig

sealed interface EngineCommandResult {
    data object Accepted : EngineCommandResult
    data object AlreadyInState : EngineCommandResult
    data class Rejected(val reason: String) : EngineCommandResult
}

enum class EngineLifecycle { NEW, INITIALIZING, INITIALIZED, FAILED, RELEASING, RELEASED }

data class EngineAvailability(
    val captureReady: Boolean = false,
    val localReady: Boolean = false,
    val cloudReady: Boolean = false,
    val issue: String? = null,
    val components: Map<String, com.autovoice.voicecore.health.ComponentStatus> = emptyMap(),
)

data class EngineInitSnapshot(
    val generation: Long,
    val lifecycle: EngineLifecycle,
    val availability: EngineAvailability = EngineAvailability(),
) {
    val ready get() = lifecycle == EngineLifecycle.INITIALIZED &&
        availability.captureReady && (availability.localReady || availability.cloudReady)
}

fun interface Registration { fun unregister() }
fun interface InitializationListener { fun onInitialization(snapshot: EngineInitSnapshot) }

data class EngineEvent<out T>(val generation: Long, val sequence: Long, val value: T)

sealed interface RecognitionEvent {
    data class Audio(val event: CaptureEvent) : RecognitionEvent
    data class Wake(val event: WakeEvent) : RecognitionEvent
    data class Transcript(val event: AsrEvent) : RecognitionEvent
    data class Established(val recordId: String, val source: RecognitionSource) : RecognitionEvent
    data class Unrecognized(val recordId: String) : RecognitionEvent
}
fun interface RecognitionListener { fun onRecognition(event: EngineEvent<RecognitionEvent>) }

sealed interface SemanticEvent {
    data class Winner(val recordId: String, val result: EngineResult, val doa: Int? = null) : SemanticEvent
    data class Caption(val recordId: String, val text: String) : SemanticEvent
    data class Pending(val recordId: String, val pending: Boolean) : SemanticEvent
    data class TextFailure(val recordId: String) : SemanticEvent
    data object RealtimeSpeechStarted : SemanticEvent
    data class RealtimeReply(val generation: Long, val responseId: String, val reply: StreamingAudioReply) : SemanticEvent
}
fun interface SemanticListener { fun onSemantic(event: EngineEvent<SemanticEvent>) }

/** A positive DOA enables one zone. Zero is accepted only by stopRecognition. */
interface RecognitionControl {
    fun startRecognition(doa: Int): EngineCommandResult
    fun stopRecognition(doa: Int): EngineCommandResult
}

/** Event subscription boundary for dialogue managers; excludes lifecycle and capture control. */
interface EngineEventSource {
    fun registerRecognitionListener(listener: RecognitionListener): Registration
    fun registerSemanticListener(listener: SemanticListener): Registration
}

interface VoiceEngine : RecognitionControl, EngineEventSource {

    suspend fun initialize(config: EngineConfig): EngineInitSnapshot
    suspend fun release()
    fun isReady(): Boolean
    fun startRecording(): EngineCommandResult
    fun stopRecording(): EngineCommandResult

    /** Repeated starts preserve the current input permit for this zone. */
    override fun startRecognition(doa: Int): EngineCommandResult
    /** Revokes new input; finalized requests remain eligible for arbitration. */
    override fun stopRecognition(doa: Int): EngineCommandResult
    fun registerInitializationListener(listener: InitializationListener): Registration
    override fun registerRecognitionListener(listener: RecognitionListener): Registration
    override fun registerSemanticListener(listener: SemanticListener): Registration
}
