package com.autovoice.common.api

import com.autovoice.voicecore.StreamingAudioReply

fun interface RecognitionLeaseFactory {
    fun acquire(): RecognitionLease
}

enum class CloudConnectionOutcome { STARTED, READY, FAILED, LOST }
data class CloudConnectionDiagnostic(val attempt: Long, val outcome: CloudConnectionOutcome)

interface RecognitionLeaseListener {
    fun onDiagnostic(event: CloudConnectionDiagnostic) {}
    fun onConnecting() {}
    fun onReady(sessionId: String) {}
    fun onLost() {}
    fun onRequestFailure() {}
    fun onCaptionReset(turnId: String) {}
    fun onRealtimeReply(generation: Long, responseId: String, reply: StreamingAudioReply) {}
}

/** One engine generation. Closing unregisters every listener without closing the shared socket. */
interface RecognitionLease : AutoCloseable {
    val communication: SpeechCommunication
    val upload: SpeechUpload
    fun observe(listener: RecognitionLeaseListener)
    suspend fun ensureReady()
    suspend fun startRealtimeChat(onFailure: () -> Unit = {}, onSpeech: () -> Unit = {})
    fun appendRealtimeAudio(pcm: ByteArray)
    fun finishRealtimeChat()
    fun isCurrentRealtimeOutput(generation: Long): Boolean
}
