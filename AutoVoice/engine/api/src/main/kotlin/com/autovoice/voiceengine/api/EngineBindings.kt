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

/** Extra controls for the Android app's capture and playback lifecycle. */
interface EngineAppControl : CaptureControl {
    fun setWeakNetwork(enabled: Boolean)
    fun onForeground()
    fun isCurrentRealtimeOutput(generation: Long): Boolean
}

/** Views of one engine generation. Releasing [engine] closes every view. */
class EngineBindings(
    val engine: VoiceEngine,
    val dialogue: EngineDialogueControl,
    val app: EngineAppControl,
    val text: EngineTextControl,
)
