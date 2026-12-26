package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure parsing, token normalization, and transcript/reply extraction helpers for {@link TurnFactReducer}.
 */
final class TurnFactReducerSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Set<String> REDACTED_TEXT = Set.of("[redacted]", "[blocked]");

    private TurnFactReducerSupport() {
    }

    static String latestTranscript(List<EventView> views, String stage) {
        return latestText(views, stage, "text", "transcript", "asrText");
    }

    static String latestReply(List<EventView> views) {
        String ttsPlay = latestText(views, "tts_play_request", "text", "speakText", "ttsText");
        if (ttsPlay != null) return ttsPlay;
        String llm = latestText(views, "llm", "llmText", "speakText", "text");
        if (llm != null) return llm;
        String execute = latestText(views, "execute", "speakText", "text");
        if (execute != null) return execute;
        String synthReq = latestText(views, "tts_synth_request", "text", "ttsText");
        if (synthReq != null) return synthReq;
        return latestText(views, "tts_synth_ok", "text", "ttsText");
    }

    static String latestText(List<EventView> views, String stage, String... keys) {
        String latest = null;
        for (EventView v : views) {
            if (!stage.equals(v.stage)) continue;
            String text = firstNonBlankString(v.payload, keys);
            if (text != null) latest = text;
        }
        if (latest == null) return null;
        String trimmed = latest.trim();
        if (trimmed.isEmpty() || REDACTED_TEXT.contains(trimmed.toLowerCase(Locale.ROOT))) {
            return null;
        }
        return latest;
    }

    static String reasons(EventView v) {
        return lower(joinNonBlank(v.row.reason(), string(v.payload.get("reason"))));
    }

    static String joinNonBlank(String a, String b) {
        if (!notBlank(a)) return notBlank(b) ? b : "";
        return notBlank(b) ? a + " " + b : a;
    }

    /** Normalized status evidence: row.result, payload.result, payload.event. */
    static Set<String> statusTokens(EventView v) {
        Set<String> tokens = new LinkedHashSet<>();
        addToken(tokens, v.row.result());
        addToken(tokens, string(v.payload.get("result")));
        addToken(tokens, string(v.payload.get("event")));
        return tokens;
    }

    static void addToken(Set<String> tokens, String raw) {
        String token = lower(trim(raw));
        if (token != null) tokens.add(token);
    }

    static String firstOf(Set<String> tokens) {
        return tokens.isEmpty() ? null : tokens.iterator().next();
    }

    static int rankOf(Set<String> order, String token) {
        int i = 0;
        for (String s : order) {
            if (s.equals(token)) return i;
            i++;
        }
        return Integer.MAX_VALUE;
    }

    static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.contains(needle);
    }

    static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    static String trim(String value) {
        return value == null ? null : value.trim();
    }

    static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    static String firstNonBlankString(Map<String, Object> payload, String... keys) {
        for (String key : keys) {
            Object value = payload.get(key);
            if (value instanceof String s && !s.isBlank()) return s;
        }
        return null;
    }

    static Long number(Object value) {
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s) {
            try {
                return (long) Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    static boolean truthy(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.doubleValue() == 1d;
        if (value instanceof String s) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            return t.equals("1") || t.equals("true") || t.equals("yes");
        }
        return false;
    }

    static String firstNonBlank(String... values) {
        for (String value : values) {
            if (notBlank(value)) return value;
        }
        return null;
    }

    static final class EventView {
        final RawEventRow row;
        final String stage;
        final Map<String, Object> payload;
        final boolean badPayload;

        EventView(RawEventRow row) {
            this.row = row;
            this.stage = row.stage() == null ? "" : row.stage();
            Map<String, Object> parsed = Map.of();
            boolean bad = false;
            String json = row.payloadJson();
            if (json != null && !json.isBlank()) {
                try {
                    JsonNode node = MAPPER.readTree(json);
                    if (node != null && node.isObject()) {
                        parsed = MAPPER.convertValue(node, MAP_TYPE);
                        if (parsed == null) parsed = Map.of();
                    } else {
                        bad = true;
                    }
                } catch (Exception e) {
                    bad = true;
                }
            }
            if (!bad && (truthy(parsed.get("bad_payload")) || truthy(parsed.get("badPayload")))) {
                bad = true;
            }
            this.payload = parsed;
            this.badPayload = bad;
        }
    }
}
