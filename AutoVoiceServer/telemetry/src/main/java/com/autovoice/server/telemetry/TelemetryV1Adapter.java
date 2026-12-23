package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import com.autovoice.server.contracts.telemetry.TelemetrySchemaV2;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Adapts the legacy {@code /round} and {@code /events} wire shapes into the v2 envelope.
 * Legacy producers have no device monotonic clock, so latency fields stay null rather than
 * fabricating wall-clock differences. Event ids are deterministic, making duplicate POSTs
 * idempotent in the v2 Bronze table.
 */
final class TelemetryV1Adapter {

    private TelemetryV1Adapter() {
    }

    static TelemetryEnvelopeV2 fromDeviceRound(TelemetryService.DeviceRoundPayload round,
                                               List<TelemetryEvent> events) {
        String source = normalizeSource(round.source());
        boolean navigationOnly = "navigation".equalsIgnoreCase(safe(round.source()));
        Map<String, Object> first = firstPayload(events);
        String flavor = text(first, "appFlavor", "flavor");
        String version = text(first, "appVersion", "version");
        String configVersion = text(first, "configVersion", "config_version");
        String model = text(first, "deviceModel", "device_model");
        List<TelemetryEventV2> converted = convert(round.recordId() == null || round.recordId().isBlank()
                        ? round.utteranceId() : round.recordId(),
                round.sessionId(), round.deviceId(), source, "client", events, navigationOnly);
        return new TelemetryEnvelopeV2(2, safe(round.deviceId()), safe(model), flavor, safe(version),
                safe(configVersion), text(first, "networkType", "network_type"), null, converted);
    }

    static TelemetryEnvelopeV2 fromServerEvent(String roundId, TelemetryEvent event,
                                               String sessionId, String deviceId) {
        List<TelemetryEventV2> converted = convert(roundId, sessionId, deviceId,
                text(event.payload(), "entryType", "entry_type", "source"),
                "server", List.of(event), isSystemOrNavigation(event.stage()));
        return new TelemetryEnvelopeV2(2, safe(deviceId), text(event.payload(), "deviceModel"),
                text(event.payload(), "appFlavor", "flavor"),
                text(event.payload(), "appVersion", "version"),
                event.configVersion().isBlank() ? text(event.payload(), "configVersion") : event.configVersion(),
                text(event.payload(), "networkType"), null, converted);
    }

    static TelemetryEnvelopeV2 fromRecognition(String roundId, TelemetryEvent event,
                                                String transcript, String sessionId, String deviceId) {
        Map<String, Object> payload = new LinkedHashMap<>(event.payload());
        if (transcript != null && !transcript.isBlank()) payload.put("text", transcript);
        return fromServerEvent(roundId, new TelemetryEvent(event.stage(), event.tsMs(), event.level(),
                payload, event.subject(), event.session(), event.turn(), event.request(),
                event.configVersion(), event.result(), event.reason(), event.sessionId(),
                event.recordId(), event.seq()), sessionId, deviceId);
    }

    private static List<TelemetryEventV2> convert(String roundId, String sessionId, String deviceId,
                                                   String source, String emitter,
                                                   List<TelemetryEvent> events, boolean navigationOnly) {
        List<TelemetryEventV2> converted = new ArrayList<>();
        if (events == null) return converted;
        int index = 0;
        for (TelemetryEvent event : events) {
            if (event == null || event.stage() == null || event.stage().isBlank()) {
                index++;
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>(event.payload());
            String stage = event.stage();
            TelemetrySchemaV2.StageDef def = TelemetrySchemaV2.STAGE_BY_ID.get(stage);
            String phase = phaseOf(stage, def);
            String uid = eventUid(roundId, event, stage, payload, index, emitter);
            boolean system = navigationOnly || isSystemOrNavigation(stage);
            String turnId = system || roundId == null || roundId.isBlank() ? null : roundId;
            String explicitEntry = text(payload, "entryType", "entry_type");
            String fallbackEntry = !"unknown".equals(source) ? source : text(payload, "source");
            String entryType = TelemetrySchemaV2.normalizeEntryType(
                    explicitEntry.isBlank() ? fallbackEntry : explicitEntry);
            if (turnId != null && entryType.equals("unknown")) entryType = "unknown";
            String result = firstNonBlank(event.result(), text(payload, "result", "event"));
            String reason = firstNonBlank(event.reason(), text(payload, "reason"));
            String domainValue = text(payload, "domain");
            String domain = inferDomain(stage, domainValue, text(payload, "intent"));
            String operationId = text(payload, "operationId", "operation_id");
            if (operationId.isBlank() && "navigation_operation".equals(stage)) {
                operationId = text(payload, "operation");
            }
            Long mono = number(payload, "deviceMonoMs", "device_mono_ms", "deviceElapsedMs");
            Long duration = number(payload, "durationMs", "duration_ms");
            String spanId = text(payload, "spanId", "span_id");
            String parentSpanId = text(payload, "parentSpanId", "parent_span_id");
            long epoch = event.tsMs() > 0 ? event.tsMs() : System.currentTimeMillis();
            if (turnId != null) {
                // A legacy entry can still contribute its entry type without changing the
                // top-level envelope semantics used by v1 queries.
                payload.putIfAbsent("entryType", entryType);
            }
            converted.add(new TelemetryEventV2(uid, turnId,
                    firstNonBlank(event.sessionId(), sessionId), blankToNull(spanId),
                    blankToNull(parentSpanId), emitter, stage, phase, epoch, mono, duration,
                    firstNonBlank(event.level(), "info"), blankToNull(result), blankToNull(reason),
                    blankToNull(domain), blankToNull(operationId), payload));
            index++;
        }
        return converted;
    }

    private static String phaseOf(String stage, TelemetrySchemaV2.StageDef def) {
        if ("vad".equals(stage)) return "end"; // legacy vad is the post-utterance anchor point
        if (def == null) return "point";
        return switch (def.kind()) {
            case "span_start" -> "start";
            case "span_end" -> "end";
            default -> "point";
        };
    }

    private static String eventUid(String roundId, TelemetryEvent event, String stage,
                                   Map<String, Object> payload, int index, String emitter) {
        String explicit = text(payload, "eventUid", "event_uid");
        if (!explicit.isBlank()) return explicit;
        Long seq = event.seq();
        if (seq == null) seq = number(payload, "seq");
        // Match the deterministic v2 client eventUid ("{turnId}:client:{seq}") when a v2-capable
        // client dual-posts to both /api/v2/telemetry/ingest and legacy /round or /events.
        // Server-originated events never carry a client seq.
        if (roundId != null && !roundId.isBlank() && seq != null) {
            return roundId + ":client:" + seq;
        }
        String position = seq != null ? Long.toString(seq) : "ts" + event.tsMs() + "-i" + index;
        String digest = digest(stage + "|" + canonical(payload));
        return "v1:" + safe(roundId) + ":" + position + ":" + digest;
    }

    private static String canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            StringBuilder out = new StringBuilder("{");
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                out.append(digestKey(entry.getKey())).append(':').append(canonical(entry.getValue())).append(',');
            }
            return out.append('}').toString();
        }
        if (value instanceof Iterable<?> list) {
            StringBuilder out = new StringBuilder("[");
            for (Object item : list) out.append(canonical(item)).append(',');
            return out.append(']').toString();
        }
        return String.valueOf(value);
    }

    private static String digestKey(String key) {
        return key.length() + ":" + key;
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 20);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean isSystemOrNavigation(String stage) {
        return "navigation_operation".equals(stage) || "navigation_result".equals(stage)
                || "navigation_handshake".equals(stage);
    }

    private static Map<String, Object> firstPayload(List<TelemetryEvent> events) {
        if (events != null) {
            for (TelemetryEvent event : events) {
                if (event != null && event.payload() != null && !event.payload().isEmpty()) {
                    return event.payload();
                }
            }
        }
        return Map.of();
    }

    private static String inferDomain(String stage, String explicit, String intent) {
        String mappedExplicit = canonicalDomain(explicit);
        if (mappedExplicit != null) return mappedExplicit;
        if (intent != null && !intent.isBlank()) {
            String trimmed = intent.trim();
            if (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
            int slash = trimmed.indexOf('/');
            String prefix = slash >= 0 ? trimmed.substring(0, slash) : trimmed;
            String mappedIntent = canonicalDomain(prefix);
            if (mappedIntent != null) return mappedIntent;
        }
        return switch (stage) {
            case "navigation_operation", "navigation_result", "navigation_handshake" -> "navigation";
            case "travel_guide_chunk" -> "travel_guide";
            case "news_chunk" -> "news";
            case "safety_block" -> "safety";
            case "skill_call" -> "skill";
            case "realtime_connect", "realtime_reconnect", "realtime_stale_generation" -> "realtime";
            default -> null;
        };
    }

    private static String canonicalDomain(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("unknown".equals(value)) return null;
        if (value.startsWith("navigation")) return "navigation";
        if (value.startsWith("travel") || value.startsWith("guide")) return "travel_guide";
        if (value.startsWith("news")) return "news";
        if (value.startsWith("skill") || value.startsWith("mcp")) return "skill";
        if (value.startsWith("realtime")) return "realtime";
        if (value.startsWith("safety")) return "safety";
        if (value.startsWith("climate") || value.startsWith("window")
                || value.startsWith("vehicle") || value.startsWith("car")) return "vehicle";
        String normalized = TelemetrySchemaV2.normalizeDomain(value);
        return "unknown".equals(normalized) ? null : normalized;
    }

    private static String normalizeSource(String source) {
        if (source == null || source.isBlank()) return "unknown";
        if ("recording_start".equals(source) || "explicit_text".equals(source)) {
            return "explicit_text".equals(source) ? "text" : "unknown";
        }
        return TelemetrySchemaV2.normalizeEntryType(source.toLowerCase());
    }

    private static String text(Map<String, Object> payload, String... keys) {
        if (payload == null) return "";
        for (String key : keys) {
            Object value = payload.get(key);
            if (value instanceof String string && !string.isBlank()) return string;
        }
        return "";
    }

    private static Long number(Map<String, Object> payload, String... keys) {
        if (payload == null) return null;
        for (String key : keys) {
            Object value = payload.get(key);
            if (value instanceof Number n) return n.longValue();
            if (value instanceof String s) {
                try {
                    return Long.parseLong(s);
                } catch (NumberFormatException ignored) {
                    // try next key
                }
            }
        }
        return null;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
