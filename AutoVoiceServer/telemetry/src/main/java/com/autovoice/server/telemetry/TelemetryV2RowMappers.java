package com.autovoice.server.telemetry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.autovoice.server.telemetry.TelemetryV2SqlSupport.nullableLong;

/** ResultSet-to-API row mappers and L2 transcript/payload redaction helpers. */
final class TelemetryV2RowMappers {
    static final String REDACTED = "[redacted]";
    private static final Set<String> L2_PAYLOAD_KEYS =
            Set.of("text", "transcript", "asrText", "llmText", "speakText", "ttsText");
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String FACT_COLUMNS = "turn_id, session_id, device_id, device_model, app_flavor, "
            + "app_version, config_version, entry_type, domain, operation_id, start_epoch_ms, end_epoch_ms, "
            + "bucket_5m, arbiter_state, execution_state, playback_state, primary_failure, final_route, "
            + "cloud_route, tts_cache_state, barge_in_type, ttfr_ms, ttfa_ms, local_nlu_ms, cloud_asr_ms, "
            + "llm_total_ms, llm_ttft_ms, arbiter_wait_ms, tts_synth_ms, tts_startup_ms, latency_state, "
            + "has_late_event, has_bad_payload, has_conflict, clock_skew_ms, asr_cloud, asr_local, "
            + "audio_path, revision, created_ms, updated_ms";
    private static final String FACT_COLUMNS_WITH_REPLY = FACT_COLUMNS + ", reply_text";

    private TelemetryV2RowMappers() {}

    static String factColumns(boolean hasReply) {
        return hasReply ? FACT_COLUMNS_WITH_REPLY : FACT_COLUMNS;
    }

    static Map<String, Object> factMap(ResultSet rs, boolean rawAuthorized, boolean hasReply) throws SQLException {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("turnId", rs.getString("turn_id"));
        m.put("sessionId", rs.getString("session_id"));
        m.put("deviceId", rs.getString("device_id"));
        m.put("deviceModel", rs.getString("device_model"));
        m.put("appFlavor", rs.getString("app_flavor"));
        m.put("appVersion", rs.getString("app_version"));
        m.put("configVersion", rs.getString("config_version"));
        m.put("entryType", rs.getString("entry_type"));
        m.put("domain", rs.getString("domain"));
        m.put("operationId", rs.getString("operation_id"));
        m.put("startEpochMs", rs.getLong("start_epoch_ms"));
        m.put("endEpochMs", nullableLong(rs, "end_epoch_ms"));
        m.put("bucket5m", rs.getLong("bucket_5m"));
        m.put("arbiterState", rs.getString("arbiter_state"));
        m.put("executionState", rs.getString("execution_state"));
        m.put("playbackState", rs.getString("playback_state"));
        m.put("primaryFailure", rs.getString("primary_failure"));
        m.put("finalRoute", rs.getString("final_route"));
        m.put("cloudRoute", rs.getString("cloud_route"));
        m.put("ttsCacheState", rs.getString("tts_cache_state"));
        m.put("bargeInType", rs.getString("barge_in_type"));
        m.put("ttfrMs", nullableLong(rs, "ttfr_ms"));
        m.put("ttfaMs", nullableLong(rs, "ttfa_ms"));
        m.put("localNluMs", nullableLong(rs, "local_nlu_ms"));
        m.put("cloudAsrMs", nullableLong(rs, "cloud_asr_ms"));
        m.put("llmTotalMs", nullableLong(rs, "llm_total_ms"));
        m.put("llmTtftMs", nullableLong(rs, "llm_ttft_ms"));
        m.put("arbiterWaitMs", nullableLong(rs, "arbiter_wait_ms"));
        m.put("ttsSynthMs", nullableLong(rs, "tts_synth_ms"));
        m.put("ttsStartupMs", nullableLong(rs, "tts_startup_ms"));
        m.put("latencyState", rs.getString("latency_state"));
        m.put("hasLateEvent", rs.getInt("has_late_event") != 0);
        m.put("hasBadPayload", rs.getInt("has_bad_payload") != 0);
        m.put("hasConflict", rs.getInt("has_conflict") != 0);
        m.put("clockSkewMs", nullableLong(rs, "clock_skew_ms"));
        m.put("asrCloud", transcript(rs.getString("asr_cloud"), rawAuthorized));
        m.put("asrLocal", transcript(rs.getString("asr_local"), rawAuthorized));
        if (hasReply) m.put("replyText", transcript(rs.getString("reply_text"), rawAuthorized));
        m.put("audioPath", rs.getString("audio_path"));
        m.put("revision", rs.getLong("revision"));
        m.put("createdMs", rs.getLong("created_ms"));
        m.put("updatedMs", rs.getLong("updated_ms"));
        return m;
    }

    static Map<String, Object> eventMap(ObjectMapper mapper, ResultSet rs, boolean rawAuthorized) throws SQLException {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("eventUid", rs.getString("event_uid"));
        m.put("turnId", rs.getString("turn_id"));
        m.put("sessionId", rs.getString("session_id"));
        m.put("deviceId", rs.getString("device_id"));
        m.put("spanId", rs.getString("span_id"));
        m.put("parentSpanId", rs.getString("parent_span_id"));
        m.put("emitter", rs.getString("emitter"));
        m.put("stage", rs.getString("stage"));
        m.put("phase", rs.getString("phase"));
        m.put("eventEpochMs", rs.getLong("event_epoch_ms"));
        m.put("deviceMonoMs", nullableLong(rs, "device_mono_ms"));
        m.put("durationMs", nullableLong(rs, "duration_ms"));
        m.put("level", rs.getString("level"));
        m.put("result", rs.getString("result"));
        m.put("reason", rs.getString("reason"));
        m.put("domain", rs.getString("domain"));
        m.put("operationId", rs.getString("operation_id"));
        m.put("payload", payload(mapper, rs.getString("payload_json"), rawAuthorized));
        m.put("receivedMs", rs.getLong("received_ms"));
        return m;
    }

    static Map<String, Object> domainOperationMap(ResultSet rs) throws SQLException {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("operationUid", rs.getString("operation_uid"));
        m.put("turnId", rs.getString("turn_id"));
        m.put("deviceId", rs.getString("device_id"));
        m.put("appFlavor", rs.getString("app_flavor"));
        m.put("appVersion", rs.getString("app_version"));
        m.put("domain", rs.getString("domain"));
        m.put("operationName", rs.getString("operation_name"));
        m.put("outcome", rs.getString("outcome"));
        m.put("durationMs", nullableLong(rs, "duration_ms"));
        m.put("finishedEpochMs", rs.getLong("finished_epoch_ms"));
        m.put("createdMs", rs.getLong("created_ms"));
        return m;
    }

    /**
     * Parses payload_json as a JSON object; invalid JSON, non-object JSON and null all yield
     * an empty map so one malformed row can never fail the detail request.
     */
    static Map<String, Object> payload(ObjectMapper mapper, String json, boolean rawAuthorized) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            JsonNode node = mapper.readTree(json);
            if (node == null || !node.isObject()) return new LinkedHashMap<>();
            Map<String, Object> parsed = mapper.convertValue(node, MAP_TYPE);
            if (parsed == null) return new LinkedHashMap<>();
            if (rawAuthorized) return parsed;
            return redactPayloadMap(parsed);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, Object> redactPayloadMap(Map<String, Object> payload) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            out.put(entry.getKey(), redactPayloadValue(entry.getKey(), entry.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object redactPayloadValue(String key, Object value) {
        if (key != null && L2_PAYLOAD_KEYS.contains(key) && value != null) {
            if (value instanceof String text && text.isBlank()) return value;
            return REDACTED;
        }
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String childKey = entry.getKey() == null ? null : String.valueOf(entry.getKey());
                copy.put(childKey, redactPayloadValue(childKey, entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) copy.add(redactPayloadValue(null, item));
            return copy;
        }
        return value;
    }

    static String transcript(String value, boolean rawAuthorized) {
        if (value == null) return null;
        if (value.isBlank()) return value;
        return rawAuthorized ? value : REDACTED;
    }
}
