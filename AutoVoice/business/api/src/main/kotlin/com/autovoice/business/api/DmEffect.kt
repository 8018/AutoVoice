package com.autovoice.business.api

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.AudioStreamEnd
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.StreamingAudioReply

/** External listening policy requested by one immutable DM decision. */
enum class ListeningPolicy { IDLE, TURN, FOLLOW_UP }

/** Playback stop reasons are values so DM never depends on the TTS implementation. */
enum class PlaybackStop { NEW_TURN, STOP_ONLY, INTERACTION_CLOSED }

/**
 * Immutable result of a DM state transition. The DM only builds these values while holding its
 * state lock; an outer EffectDispatcher executes them in FIFO order after the lock is released.
 *
 * There is deliberately no effect/task id beyond sessionId, recordId and the task's local `ver`.
 */
sealed interface DmEffect {
    data class Speak(
        val sessionId: String,
        val recordId: String,
        val text: String? = null,
        val audioReply: AudioReply? = null,
    ) : DmEffect {
        init {
            require(sessionId.isNotBlank() && recordId.isNotBlank())
            require(!text.isNullOrBlank() || audioReply != null)
        }
    }

    data class PresentTask(
        val key: TaskKey,
        val domain: String,
        val payload: Any,
    ) : DmEffect {
        init { require(domain.isNotBlank()) }
    }

    data class SetListeningPolicy(
        val sessionId: String,
        val recordId: String?,
        val route: ListeningPolicy,
    ) : DmEffect {
        init { require(sessionId.isNotBlank()) }
    }

    data class StreamAudio(
        val sessionId: String,
        val recordId: String,
        val reply: StreamingAudioReply,
    ) : DmEffect {
        init { require(sessionId.isNotBlank() && recordId.isNotBlank()) }
    }

    data class StreamRealtimeAudio(
        val sessionId: String,
        val responseId: String,
        val playbackGeneration: Long,
        val reply: StreamingAudioReply,
    ) : DmEffect {
        init {
            require(sessionId.isNotBlank() && responseId.isNotBlank() && playbackGeneration >= 0)
        }
    }

    data class PublishContext(
        val key: TaskKey,
        val contextPayload: Map<String, Any>,
    ) : DmEffect

    data class CloseContext(val key: TaskKey) : DmEffect

    data class ExecuteBusiness(
        val sessionId: String,
        val recordId: String,
        val intent: Intent,
        val taskKey: TaskKey? = null,
    ) : DmEffect {
        init { require(sessionId.isNotBlank() && recordId.isNotBlank()) }
    }

    data class EndTask(val end: TaskEnd) : DmEffect

    data class StopPlayback(
        val sessionId: String,
        val reason: PlaybackStop,
    ) : DmEffect {
        init { require(sessionId.isNotBlank()) }
    }
}

/** Receipts fed back by the dispatcher. All are identity-bound so stale results cannot win. */
sealed interface DmReceipt {
    val sessionId: String
    val recordId: String
    val ver: Int?

    data class BusinessCompleted(
        override val sessionId: String,
        override val recordId: String,
        override val ver: Int? = null,
        val result: BusinessResult,
    ) : DmReceipt

    data class BusinessFailed(
        override val sessionId: String,
        override val recordId: String,
        override val ver: Int? = null,
    ) : DmReceipt

    data class PlaybackStarted(
        override val sessionId: String,
        override val recordId: String,
        override val ver: Int? = null,
    ) : DmReceipt

    data class PlaybackEnded(
        override val sessionId: String,
        override val recordId: String,
        override val ver: Int? = null,
    ) : DmReceipt

    data class PlaybackFailed(
        override val sessionId: String,
        override val recordId: String,
        override val ver: Int? = null,
    ) : DmReceipt
}
