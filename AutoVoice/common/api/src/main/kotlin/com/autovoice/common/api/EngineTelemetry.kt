package com.autovoice.common.api

/** Only capture and recognition events. Session identity, upload policy and lifetime belong to the app. */
interface EngineTelemetry {
    fun begin(utteranceId: String, entryType: String)
    fun record(stage: String, level: String, payload: Map<String, Any?>)
    fun recordFor(utteranceId: String, stage: String, level: String, payload: Map<String, Any?>)
    fun end(utteranceId: String, reason: String?)
    fun uploadAudio(utteranceId: String, pcm: ByteArray)
}
