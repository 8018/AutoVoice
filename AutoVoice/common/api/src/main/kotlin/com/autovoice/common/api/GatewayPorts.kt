package com.autovoice.common.api

import com.autovoice.voicecore.AudioReply
import com.autovoice.voicecore.GatewayMessage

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
    fun register(types: Set<String>, listener: (GatewayMessage) -> Unit): SpeechSubscription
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
    fun register(types: Set<String>, listener: (GatewayMessage) -> Unit): SpeechSubscription
    fun onEpochClosed(epoch: Long, onClosed: (Long, Throwable) -> Unit): AutoCloseable
    fun sendPcmTtsRequest(text: String, ttsId: String, turnId: String?, epoch: Long)
    suspend fun requestAudioTts(text: String, ttsId: String, turnId: String?, epoch: Long): AudioReply
}
