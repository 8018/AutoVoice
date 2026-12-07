package com.autovoice.voiceengine.api

import com.autovoice.voicecore.NluResult
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.StreamingAudioReply

/** DM controls new input. Closing recognition leaves finalized requests eligible for arbitration. */
interface EngineSessionControl {
    val recognitionEnabled: Boolean
    fun startRecognition(doa: Int = MONO_INPUT_ZONE): EngineCommandResult
    /** Zero closes all zones. */
    fun stopRecognition(doa: Int = 0): EngineCommandResult
    fun submitText(requestId: String, text: String): TextSubmission
    fun finalizeTextInput(requestId: String): Boolean
    fun confirmTurn(recordId: String)
    fun releaseReplyText(recordId: String)
}

/** The Android mono capture channel has one simulated direction of arrival. */
const val MONO_INPUT_ZONE = 1

data class Capture(val recordId: String, val doa: Int)

sealed interface CaptureEvent {
    val capture: Capture
    data class Started(override val capture: Capture, val interruptPlayback: Boolean) : CaptureEvent
    data class Opened(override val capture: Capture) : CaptureEvent
    data class Finalized(override val capture: Capture) : CaptureEvent
    data class Cancelled(override val capture: Capture) : CaptureEvent
}

data class WakeEvent(val keyword: String, val doa: Int, val eventId: String)

data class AsrEvent(
    val recordId: String,
    val doa: Int,
    val source: RecognitionSource,
    val text: String,
    val isFinal: Boolean,
    val realtime: Boolean = false,
)

enum class TextSubmission { ACCEPTED, DUPLICATE_REQUEST, BUSY, NO_ROUTE }
enum class RecognitionSource { LOCAL, CLOUD }

/** Only the selected semantic result leaves the engine. */
sealed interface EngineResult {
    data class Cloud(val reply: Reply) : EngineResult
    data class Local(val nlu: NluResult) : EngineResult
}

/** Input evidence and accepted results retain their original request identity across the boundary. */
interface EngineEvents {
    fun onCapture(event: CaptureEvent)
    fun onWake(event: WakeEvent)
    fun onRecognized(event: AsrEvent)
    fun onReplyCaption(turnId: String, text: String)
    fun onAsrTurnEstablished(turnId: String, source: RecognitionSource)
    fun setCloudPending(turnId: String, pending: Boolean)
    fun onTurnResult(turnId: String, winner: EngineResult)
    fun onAudioResult(turnId: String, winner: EngineResult, doa: Int) = onTurnResult(turnId, winner)
    fun onTurnUnrecognized(turnId: String): Boolean
    fun onTextFailure(turnId: String): Boolean
    fun onRealtimeSpeechStarted()
    fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply)
}
