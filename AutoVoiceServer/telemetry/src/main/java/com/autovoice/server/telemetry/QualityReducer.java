package com.autovoice.server.telemetry;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Per-round precedence is independent of arrival order. Never store utterance text. */
final class QualityReducer {
    static final Map<String,List<String>> STATES = Map.of(
            "arbiter", List.of("failed","fallback","routed","unknown","absent"),
            "execution", List.of("failed","rejected","applied","duplicate","unknown","absent"),
            "playback", List.of("failed","interrupted","completed","unknown","pending","absent"),
            "primary", List.of("arbiter","execution","playback","none"),
            "cache", List.of("hit","miss","mixed","absent"),
            "route", List.of("llm","nlu-traditional","cloud","other","multiple","absent"),
            "spanState", List.of("missing","invalid","valid"));
    private final String id, device;
    private final long start;
    private final Long end;
    private String arbiter = "absent", execution = "absent", playback = "absent", route;
    private boolean hit, miss, multiple, conflict, bad;

    QualityReducer(String id, String device, long start, Long end) {
        this.id = id;
        this.device = device;
        this.start = start;
        this.end = end;
    }

    private static String prefer(String field, String current, String candidate) {
        var order = STATES.get(field);
        return order.indexOf(candidate) < order.indexOf(current) ? candidate : current;
    }

    void add(long eventId, String stage, String reason, String via, String result, String event, boolean malformed) {
        bad |= malformed;
        switch (stage) {
            case "device_arbiter" -> arbiter = prefer("arbiter", arbiter,
                    "both_failed".equals(reason) ? "failed" :
                    "cloud_timeout_use_local".equals(reason) ? "fallback" :
                    "local".equals(via) || "cloud".equals(via) ? "routed" : "unknown");
            case "execute" -> execution = prefer("execution", execution,
                    result != null && Set.of("failed","rejected","applied","duplicate").contains(result)
                            ? result : "unknown");
            case "tts_play_end" -> {
                conflict |= result != null && event != null && !result.equals(event);
                playback = prefer("playback", playback,
                        "failed".equals(event) || "failed".equals(result) ? "failed" :
                        "completed".equals(event) || "completed".equals(result) ? "completed" : "unknown");
            }
            case "tts_play_interrupted" -> playback = prefer("playback", playback, "interrupted");
            case "tts_play_start", "tts_play_request" -> playback = prefer("playback", playback, "pending");
            case "tts_cache_hit" -> hit = true;
            case "tts_cache_miss" -> miss = true;
            case "cloud_arbiter" -> {
                if (via != null && !via.isBlank()) {
                    multiple |= route != null && !route.equals(via);
                    route = via;
                }
            }
        }
    }

    QualityFact finish() {
        String primary = arbiter.equals("failed") ? "arbiter" : execution.equals("failed") ? "execution"
                : playback.equals("failed") ? "playback" : "none";
        String cache = hit && miss ? "mixed" : hit ? "hit" : miss ? "miss" : "absent";
        String routing = multiple ? "multiple" : route == null ? "absent" :
                Set.of("llm","nlu-traditional","cloud").contains(route) ? route : "other";
        String state = end == null || end <= 0 ? "missing" :
                end <= start || end - start > 86_400_000 ? "invalid" : "valid";
        return new QualityFact(id, device, start, end, state.equals("valid") ? end - start : null,
                state, arbiter, execution, playback, primary, cache, routing, conflict, bad, null, null);
    }
}
