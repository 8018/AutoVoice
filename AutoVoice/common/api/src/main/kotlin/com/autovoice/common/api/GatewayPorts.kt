package com.autovoice.common.api

import com.autovoice.voicecore.AudioReply

enum class ContentOperation { START, DELTA, COMPLETE, ERROR, INVALID }

data class ContentFrame(
    val connectionEpoch: Long, val turnId: String, val segmentId: String,
    val operation: ContentOperation, val text: String, val speech: String?, val sequence: Int,
)

sealed interface PcmEvent {
    val connectionEpoch: Long
    val segmentId: String
    data class Samples(override val connectionEpoch: Long, override val segmentId: String,
                       val sequence: Int, val bytes: ByteArray) : PcmEvent
    data class End(override val connectionEpoch: Long, override val segmentId: String,
                   val sequence: Int) : PcmEvent
    data class Failure(override val connectionEpoch: Long, override val segmentId: String,
                       val error: GatewayTransportException) : PcmEvent
}

/** Transport-agnostic gateway failure exposed across :common:api boundaries. */
open class GatewayTransportException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Port used by :business to bind news/document streams over the shared gateway connection
 * without depending on :common's OkHttp/Retrofit transport implementation.
 */
interface ContentStreamGatewayPort : AutoCloseable {
    val connectionEpoch: Long?
    fun contentTarget(turnId: String): Pair<Long, String>?
    fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable
    fun onNews(listener: (ContentFrame) -> Unit): SpeechSubscription
    fun onDocument(listener: (ContentFrame) -> Unit): SpeechSubscription
    fun newsStart(segmentId: String, turnId: String, epoch: Long)
    fun travelStart(segmentId: String, turnId: String, epoch: Long)
    fun cancelTurn(segmentId: String, reason: String, epoch: Long)
    fun observeLost(onLost: () -> Unit)
}

/**
 * Port used by :tts to synthesize audio over the shared gateway connection
 * without depending on :common's OkHttp/Retrofit transport implementation.
 */
interface TtsGatewayPort {
    val supportsPcmTts: Boolean
    suspend fun ensureReady()
    fun requireEpoch(): Long
    fun onPcm(segmentId: String, listener: (PcmEvent) -> Unit): SpeechSubscription
    fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable
    fun sendPcmTtsRequest(text: String, ttsId: String, turnId: String?, epoch: Long)
    suspend fun requestAudioTts(text: String, ttsId: String, turnId: String?, epoch: Long): AudioReply
}
