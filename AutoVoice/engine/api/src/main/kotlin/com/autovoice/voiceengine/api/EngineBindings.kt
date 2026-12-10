package com.autovoice.voiceengine.api

interface EngineDialogueControl : RecognitionControl {
    /** Revokes the previous interaction's permits before opening the wake zone. */
    fun restartRecognitionForWake(doa: Int): EngineCommandResult
    fun confirmTurn(recordId: String)
    fun releaseReplyText(recordId: String)
}

/** Reserve a bounded slot before DM admission; exactly one commit or cancel may claim it. */
interface EngineTextControl {
    fun reserveText(requestId: String, text: String): TextSubmission
    fun commitText(requestId: String): Boolean
    fun cancelText(requestId: String): Boolean
}

/**
 * DM-facing narrow port: recognition admission, turn confirmation, text submission,
 * microphone route policy and event subscription. Never exposes engine lifecycle or physical recording.
 */
interface EngineDialoguePort : EngineDialogueControl, EngineTextControl, EngineEventSource {
    fun setRoute(route: MicrophoneRoute)
}

/** Extra controls for the Android app's capture and playback lifecycle. */
interface EngineAppControl : CaptureControl {
    fun setWeakNetwork(enabled: Boolean)
    fun onForeground()
    fun isCurrentRealtimeOutput(generation: Long): Boolean
}

/**
 * Isolated role views of one engine generation. Releasing [engine] closes every view.
 * Each view is wrapped in its own delegate so callers cannot downcast across boundaries.
 */
class EngineBindings(
    engine: VoiceEngine,
    dialogue: EngineDialoguePort,
    app: EngineAppControl,
) {
    val engine: VoiceEngine = object : VoiceEngine by engine {}
    val dialogue: EngineDialoguePort = object : EngineDialoguePort by dialogue {}
    val app: EngineAppControl = object : EngineAppControl by app {}
}
