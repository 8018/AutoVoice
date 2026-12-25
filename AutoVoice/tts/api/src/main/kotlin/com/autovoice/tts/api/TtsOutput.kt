package com.autovoice.tts.api

import kotlinx.coroutines.flow.StateFlow
import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.StreamingAudioReply

/** Realtime chat uses a session generation, not the ordinary dialogue turn ID. */
data class RealtimePlaybackToken(val generation: Long, val responseId: String) {
    init { require(generation > 0 && responseId.isNotBlank()) }
    val playbackOwner: String get() = "chat:$generation:$responseId"
}

/** The gateway returns the whole audio file. Allow transfer, then driver startup, then DM recovery. */
object PlaybackTimeouts {
    const val SYNTHESIS_AND_DOWNLOAD_MS = 15_000L
    const val PREPARE_MS = SYNTHESIS_AND_DOWNLOAD_MS + 5_000L
    const val RESPONSE_MS = PREPARE_MS + 5_000L
}

enum class PlaybackStage(val wire: String) {
    STARTED("start"), COMPLETED("completed"), FAILED("failed"), INTERRUPTED("interrupted")
}

enum class PlaybackInterruptionReason(val wire: String) {
    NEW_TURN("new_turn"), STOP_ONLY("stop_only"), INTERACTION_CLOSED("interaction_closed"),
    REPLACED_OUTPUT("replaced_output"), DRIVER_INTERRUPTED("driver_interrupted"),
}

/** Unified output API. Consumers do not coordinate synthesis, cache, stream or playback state. */
interface TtsOutput {
    /** True while the current driver is playing audible output. */
    val speaking: StateFlow<Boolean>

    fun speak(turnId: String, text: String)
    fun play(turnId: String, reply: AudioReply)
    fun playStream(turnId: String, reply: StreamingAudioReply, onComplete: (AudioStreamEnd) -> Unit)
    fun playRealtimeStream(token: RealtimePlaybackToken, reply: StreamingAudioReply,
                           onComplete: (AudioStreamEnd) -> Unit)
    fun stop(reason: PlaybackInterruptionReason = PlaybackInterruptionReason.STOP_ONLY)
}
