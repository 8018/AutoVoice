package com.autovoice.common.telemetry

import com.google.gson.annotations.SerializedName

/**
 * Telemetry 2.0 ingestion wire models (`POST /api/v2/telemetry/ingest`).
 *
 * These mirror the server-side `TelemetryEnvelopeV2` / `TelemetryEventV2` contracts. The v1
 * [TelemetryRoundPayload] / [TelemetryEventPayload] models stay untouched for the legacy endpoint.
 */
data class TelemetryClientHealth(
    @SerializedName("seqStart") val seqStart: Long = 0L,
    @SerializedName("seqEnd") val seqEnd: Long = 0L,
    @SerializedName("droppedJson") val droppedJson: Long = 0L,
    @SerializedName("droppedAudio") val droppedAudio: Long = 0L,
    @SerializedName("bufferedRounds") val bufferedRounds: Long = 0L,
)

data class TelemetryEnvelopeV2(
    @SerializedName("schemaVersion") val schemaVersion: Int = TelemetrySchemaV2.SCHEMA_VERSION,
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("deviceModel") val deviceModel: String = "",
    @SerializedName("appFlavor") val appFlavor: String = "unknown",
    @SerializedName("appVersion") val appVersion: String = "",
    @SerializedName("configVersion") val configVersion: String = "",
    @SerializedName("networkType") val networkType: String = "unknown",
    @SerializedName("clientHealth") val clientHealth: TelemetryClientHealth = TelemetryClientHealth(),
    @SerializedName("events") val events: List<TelemetryEventV2> = emptyList(),
)

data class TelemetryEventV2(
    @SerializedName("eventUid") val eventUid: String,
    /** Null only for system-level events (e.g. navigation triggered outside a voice turn). */
    @SerializedName("turnId") val turnId: String? = null,
    @SerializedName("sessionId") val sessionId: String = "",
    @SerializedName("spanId") val spanId: String? = null,
    @SerializedName("parentSpanId") val parentSpanId: String? = null,
    @SerializedName("emitter") val emitter: String = "client",
    @SerializedName("stage") val stage: String,
    @SerializedName("phase") val phase: String = "point",
    @SerializedName("eventEpochMs") val eventEpochMs: Long = 0L,
    @SerializedName("deviceMonoMs") val deviceMonoMs: Long? = null,
    @SerializedName("durationMs") val durationMs: Long? = null,
    @SerializedName("level") val level: String = "info",
    @SerializedName("result") val result: String? = null,
    @SerializedName("reason") val reason: String? = null,
    @SerializedName("domain") val domain: String? = null,
    @SerializedName("operationId") val operationId: String? = null,
    @SerializedName("payload") val payload: Map<String, Any?> = emptyMap(),
)
