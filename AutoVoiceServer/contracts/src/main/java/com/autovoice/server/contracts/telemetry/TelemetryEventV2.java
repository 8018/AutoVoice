package com.autovoice.server.contracts.telemetry;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Telemetry v2 event envelope. Every event has an idempotent eventUid and keeps its
 * span/phase, dual clocks, domain context and full (sanitized) payload.
 */
public record TelemetryEventV2(
        @JsonProperty("eventUid") String eventUid,
        @JsonProperty("turnId") String turnId,
        @JsonProperty("sessionId") String sessionId,
        @JsonProperty("spanId") String spanId,
        @JsonProperty("parentSpanId") String parentSpanId,
        @JsonProperty("emitter") String emitter,
        @JsonProperty("stage") String stage,
        @JsonProperty("phase") String phase,
        @JsonProperty("eventEpochMs") Long eventEpochMs,
        @JsonProperty("deviceMonoMs") Long deviceMonoMs,
        @JsonProperty("durationMs") Long durationMs,
        @JsonProperty("level") String level,
        @JsonProperty("result") String result,
        @JsonProperty("reason") String reason,
        @JsonProperty("domain") String domain,
        @JsonProperty("operationId") String operationId,
        @JsonProperty("payload") Map<String, Object> payload) {

    @JsonCreator
    public TelemetryEventV2 {
        eventUid = eventUid == null ? "" : eventUid;
        turnId = blankToNull(turnId);
        sessionId = sessionId == null ? "" : sessionId;
        spanId = blankToNull(spanId);
        parentSpanId = blankToNull(parentSpanId);
        emitter = emitter == null || emitter.isBlank() ? "client" : emitter;
        stage = stage == null ? "" : stage;
        phase = phase == null || phase.isBlank() ? "point" : phase;
        level = level == null || level.isBlank() ? "info" : level;
        result = blankToNull(result);
        reason = blankToNull(reason);
        domain = blankToNull(domain);
        operationId = blankToNull(operationId);
        payload = payload == null ? Map.of() : new LinkedHashMap<>(payload);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public TelemetryEventV2 withPayload(Map<String, Object> replacement) {
        return new TelemetryEventV2(eventUid, turnId, sessionId, spanId, parentSpanId, emitter,
                stage, phase, eventEpochMs, deviceMonoMs, durationMs, level, result, reason,
                domain, operationId, replacement);
    }
}
