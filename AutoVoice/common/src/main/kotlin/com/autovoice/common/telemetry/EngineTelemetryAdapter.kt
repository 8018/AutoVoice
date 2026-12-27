package com.autovoice.common.telemetry

import com.autovoice.common.api.EngineTelemetry

fun TelemetryClient.engineTelemetry(): EngineTelemetry = object : EngineTelemetry {
    override fun begin(utteranceId: String, entryType: String) =
        this@engineTelemetry.begin(utteranceId, entryType)
    override fun record(stage: String, level: String, payload: Map<String, Any?>) =
        this@engineTelemetry.record(stage, level, payload)
    override fun recordFor(utteranceId: String, stage: String, level: String, payload: Map<String, Any?>) =
        this@engineTelemetry.recordFor(utteranceId, stage, level, payload)
    override fun end(utteranceId: String, reason: String?) = this@engineTelemetry.end(utteranceId, reason)
    override fun uploadAudio(utteranceId: String, pcm: ByteArray) = this@engineTelemetry.uploadAudio(utteranceId, pcm)
}
