package com.autovoice.common.api

/** Wire operations for the upload associated with a single speech turn. */
interface SpeechUpload {
    fun beginStreamingTurn(utteranceId: String, inputAllowed: () -> Boolean = { true })
    fun appendStreamingAudio(pcm: ByteArray)
    fun finishStreamingTurn(utteranceId: String)
    fun cancelStreamingTurn(utteranceId: String)
    fun commitStreamingTurn(utteranceId: String)
    fun isInputFinalized(utteranceId: String): Boolean
}
