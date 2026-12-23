package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetrySchemaV2;
import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic, arrival-order-independent reduction of every raw event of one turn into a
 * {@code v2_turn_facts} row (implementation contract §8).
 *
 * <p>The reducer is a pure function: it never touches the database or the clock. Callers
 * persist the returned fact, assign {@code revision}/{@code createdMs}/{@code updatedMs}
 * (see {@link TurnFact#withLifecycle(long, long, long, String)}) and maintain rollups with
 * {@link RollupUpdater}.</p>
 *
 * <p>Canonical event order is {@code (eventEpochMs ASC, id ASC, eventUid ASC)}. Duplicate
 * {@code eventUid}s are collapsed first (the row that sorts last wins). The "latest" rule
 * means the last row in canonical order and the "earliest monotonic" rule means the
 * smallest non-null {@code deviceMonoMs}.</p>
 */
public final class TurnFactReducer {

    /** A computed latency outside {@code [0, 120000]} ms is invalid. */
    public static final long MAX_LATENCY_MS = 120_000L;
    /** {@code max(received_ms) - min(received_ms) > 500} marks a turn as late-arriving. */
    public static final long LATE_EVENT_THRESHOLD_MS = 500L;
    /** Rollup bucket width (5 minutes). */
    public static final long BUCKET_MS = 300_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final Set<String> VALID_ENTRY_TYPES = Set.copyOf(TelemetrySchemaV2.ENTRY_TYPES);
    private static final Set<String> VALID_CLOUD_ROUTES =
            Set.of("llm", "nlu-traditional", "skill", "safety");
    private static final Set<String> EXECUTION_RANK =
            new LinkedHashSet<>(List.of("failed", "rejected", "applied", "duplicate"));
    private static final Set<String> CLOUD_ARBITER_STAGES = Set.of("cloud_arbiter");
    private static final Set<String> TERMINAL_TIMEOUT_STAGES = Set.of(
            "turn_finished", "execute", "tts_play_end", "tts_play_interrupted",
            "tts_synth_failed", "navigation_operation");
    private static final Set<String> L2_TEXT_KEYS = Set.of("text", "transcript", "asrText");
    private static final Set<String> REDACTED_TEXT = Set.of("[redacted]", "[blocked]");

    private TurnFactReducer() {
    }

    /**
     * Reduce all raw events belonging to one turn.
     *
     * @param events    all raw rows for the turn (duplicates and any order are tolerated)
     * @param createdAt timestamp stored in {@code created_ms} (pure function, not clock)
     * @param updatedAt timestamp stored in {@code updated_ms}
     * @return fact with {@code revision == 0}; the pipeline assigns lifecycle fields
     * @throws IllegalArgumentException for an empty list, a missing turn id or mixed turn ids
     */
    public static TurnFact reduce(List<RawEventRow> events, long createdAt, long updatedAt) {
        if (events == null || events.isEmpty()) {
            throw new IllegalArgumentException("cannot reduce an empty turn event list");
        }
        List<RawEventRow> rows = deduplicateAndSort(events);
        String turnId = null;
        for (RawEventRow row : rows) {
            if (row.turnId() != null && !row.turnId().isBlank()) {
                if (turnId == null) {
                    turnId = row.turnId();
                } else if (!turnId.equals(row.turnId())) {
                    throw new IllegalArgumentException(
                            "all raw events must belong to one turn: " + turnId + " != " + row.turnId());
                }
            }
        }
        if (turnId == null) {
            throw new IllegalArgumentException("turn fact requires at least one non-blank turnId");
        }
        List<EventView> views = new ArrayList<>(rows.size());
        for (RawEventRow row : rows) {
            views.add(new EventView(row));
        }
        return reduceViews(turnId, views, createdAt, updatedAt);
    }

    private static List<RawEventRow> deduplicateAndSort(List<RawEventRow> events) {
        Map<String, RawEventRow> unique = new LinkedHashMap<>();
        int anonymous = 0;
        for (RawEventRow event : events) {
            String uid = event.eventUid();
            String key = uid == null || uid.isBlank() ? "\u0000anon" + (anonymous++) : uid;
            RawEventRow previous = unique.get(key);
            // Keep the canonically first row for duplicates (audit parity); ties on the
            // canonical key are broken by a deterministic content fingerprint.
            if (previous == null || compareCanonical(event, previous) < 0
                    || (compareCanonical(event, previous) == 0
                        && fingerprint(event).compareTo(fingerprint(previous)) < 0)) {
                unique.put(key, event);
            }
        }
        List<RawEventRow> rows = new ArrayList<>(unique.values());
        rows.sort(TurnFactReducer::compareCanonical);
        return rows;
    }

    static int compareCanonical(RawEventRow a, RawEventRow b) {
        int c = Long.compare(a.eventEpochMs(), b.eventEpochMs());
        if (c != 0) return c;
        c = Long.compare(a.id(), b.id());
        if (c != 0) return c;
        String au = a.eventUid() == null ? "" : a.eventUid();
        String bu = b.eventUid() == null ? "" : b.eventUid();
        return au.compareTo(bu);
    }

    private static String fingerprint(RawEventRow r) {
        return String.valueOf(r.id()) + '\u0000' + r.eventUid() + '\u0000' + r.turnId()
                + '\u0000' + r.sessionId() + '\u0000' + r.deviceId() + '\u0000' + r.deviceModel()
                + '\u0000' + r.appFlavor() + '\u0000' + r.appVersion() + '\u0000'
                + r.configVersion() + '\u0000' + r.spanId() + '\u0000' + r.parentSpanId()
                + '\u0000' + r.emitter() + '\u0000' + r.stage() + '\u0000' + r.phase()
                + '\u0000' + r.eventEpochMs() + '\u0000' + r.deviceMonoMs() + '\u0000'
                + r.durationMs() + '\u0000' + r.level() + '\u0000' + r.result() + '\u0000'
                + r.reason() + '\u0000' + r.domain() + '\u0000' + r.operationId() + '\u0000'
                + r.payloadJson() + '\u0000' + r.receivedMs();
    }

    private static TurnFact reduceViews(String turnId, List<EventView> views,
                                        long createdAt, long updatedAt) {
        // ---- metadata: latest non-blank value in canonical order -------------------------
        String sessionId = "";
        String deviceId = "";
        String deviceModel = "";
        String appVersion = "";
        String configVersion = "";
        String operationId = "";
        String appFlavor = "unknown";
        for (EventView v : views) {
            RawEventRow r = v.row;
            if (notBlank(r.sessionId())) sessionId = r.sessionId();
            if (notBlank(r.deviceId())) deviceId = r.deviceId();
            if (notBlank(r.deviceModel())) deviceModel = r.deviceModel();
            if (notBlank(r.appVersion())) appVersion = r.appVersion();
            if (notBlank(r.configVersion())) configVersion = r.configVersion();
            if (notBlank(r.operationId())) operationId = r.operationId();
            String candidateFlavor = normalizeFlavor(r.appFlavor());
            if (!"unknown".equals(candidateFlavor)) appFlavor = candidateFlavor;
        }

        String entryType = resolveEntryType(views);
        String domain = resolveDomain(views);

        long startEpochMs = views.get(0).row.eventEpochMs();
        Long endEpochMs = null;
        for (EventView v : views) {
            if ("turn_finished".equals(v.stage)) endEpochMs = v.row.eventEpochMs();
        }
        long bucket5m = (startEpochMs / BUCKET_MS) * BUCKET_MS;

        // ---- anchor (EoU) ---------------------------------------------------------------
        Long anchor;
        if ("text".equals(entryType)) {
            anchor = null;
            for (EventView v : views) {
                if ("utterance_start".equals(v.stage) && v.row.deviceMonoMs() != null) {
                    anchor = v.row.deviceMonoMs();
                    break;
                }
            }
        } else {
            anchor = null;
            for (EventView v : views) {
                if (isVadEnd(v) && v.row.deviceMonoMs() != null) {
                    anchor = v.row.deviceMonoMs();
                }
            }
        }

        // ---- latency dimensions ---------------------------------------------------------
        Long firstFeedbackMono = null;
        for (EventView v : views) {
            boolean candidate = ("execute".equals(v.stage) && isAppliedExecute(v))
                    || "first_feedback".equals(v.stage)
                    || "tts_play_start".equals(v.stage);
            if (candidate) firstFeedbackMono = min(firstFeedbackMono, v.row.deviceMonoMs());
        }
        Long firstPlayStart = minMono(views, "tts_play_start");
        Long firstLocalNlu = minMono(views, "local_nlu");
        Long firstArbiter = minMono(views, "device_arbiter");

        Long ttfrMs = difference(firstFeedbackMono, anchor);
        Long ttfaMs = difference(firstPlayStart, anchor);
        Long localNluMs = difference(firstLocalNlu, anchor);
        Long arbiterWaitMs = difference(firstArbiter, anchor);

        Long ttsStartupMs = null;
        if (firstPlayStart != null) {
            Long nearestRequest = null;
            for (EventView v : views) {
                if (!"tts_play_request".equals(v.stage)) continue;
                Long mono = v.row.deviceMonoMs();
                if (mono == null || mono > firstPlayStart) continue;
                if (nearestRequest == null || mono > nearestRequest) nearestRequest = mono;
            }
            if (nearestRequest != null) ttsStartupMs = firstPlayStart - nearestRequest;
        }

        Long cloudAsrMs = resolveCloudAsrMs(views);
        Long llmTotalMs = null;
        Long llmTtftMs = null;
        // First llm event carrying a duration defines llm_total and llm_ttft (payload ttft
        // fields if present, otherwise that same event's duration).
        for (EventView v : views) {
            if (!"llm".equals(v.stage) || v.row.durationMs() == null) continue;
            llmTotalMs = v.row.durationMs();
            Long ttft = number(v.payload.get("ttftMs"));
            if (ttft == null) ttft = number(v.payload.get("ttft_ms"));
            llmTtftMs = ttft != null ? ttft : llmTotalMs;
            break;
        }
        if (llmTotalMs == null) {
            // No duration anywhere: fall back to the first llm event's ttft payload.
            for (EventView v : views) {
                if (!"llm".equals(v.stage)) continue;
                Long ttft = number(v.payload.get("ttftMs"));
                if (ttft == null) ttft = number(v.payload.get("ttft_ms"));
                if (ttft != null) {
                    llmTtftMs = ttft;
                    break;
                }
            }
        }

        Long ttsSynthMs = null;
        for (EventView v : views) {
            if (("tts_synth_ok".equals(v.stage) || "tts_synth_failed".equals(v.stage))
                    && v.row.durationMs() != null) {
                ttsSynthMs = v.row.durationMs();
                break;
            }
        }

        boolean latencyInvalid = false;
        Latency lat = new Latency(ttfrMs, ttfaMs, localNluMs, cloudAsrMs, llmTotalMs,
                llmTtftMs, arbiterWaitMs, ttsSynthMs, ttsStartupMs);
        latencyInvalid = lat.validate(MAX_LATENCY_MS);
        String latencyState = latencyInvalid ? "invalid"
                : (lat.ttfrMs == null && lat.ttfaMs == null ? "missing" : "valid");

        // ---- stage states ---------------------------------------------------------------
        String arbiterState = classifyArbiter(views);
        String executionState = classifyExecution(views);
        String playbackState = classifyPlayback(views);
        String finalRoute = classifyFinalRoute(views);
        String cloudRoute = classifyCloudRoute(views);
        String primaryFailure;
        if ("failed".equals(arbiterState)) {
            primaryFailure = "arbiter";
        } else if ("failed".equals(executionState)) {
            primaryFailure = "execution";
        } else if ("failed".equals(playbackState)) {
            primaryFailure = "playback";
        } else {
            primaryFailure = hasTerminalTimeout(views) ? "timeout" : "none";
        }

        boolean anyHit = false;
        boolean anyMiss = false;
        boolean anyInterrupted = false;
        boolean userBargeIn = false;
        for (EventView v : views) {
            if ("tts_cache_hit".equals(v.stage)) anyHit = true;
            if ("tts_cache_miss".equals(v.stage)) anyMiss = true;
            if ("tts_play_interrupted".equals(v.stage)) {
                anyInterrupted = true;
                String barge = lower(string(v.payload.get("bargeInType")));
                if (barge == null) barge = lower(string(v.payload.get("barge_in_type")));
                String reason = lower(string(v.payload.get("reason")));
                if ("user_barge_in".equals(barge) || contains(reason, "user_barge_in")
                        || contains(lower(v.row.reason()), "user_barge_in")) {
                    userBargeIn = true;
                }
            }
        }
        String ttsCacheState = anyHit && anyMiss ? "mixed" : anyHit ? "hit" : anyMiss ? "miss" : "absent";
        String bargeInType = userBargeIn ? "user_barge_in"
                : anyInterrupted ? "system_preempted" : "none";

        // ---- data quality ---------------------------------------------------------------
        long minReceived = Long.MAX_VALUE;
        long maxReceived = Long.MIN_VALUE;
        long minSkew = Long.MAX_VALUE;
        boolean badPayload = false;
        for (EventView v : views) {
            long received = v.row.receivedMs();
            if (received < minReceived) minReceived = received;
            if (received > maxReceived) maxReceived = received;
            long skew = received - v.row.eventEpochMs();
            if (skew < minSkew) minSkew = skew;
            badPayload |= v.badPayload;
        }
        boolean hasLateEvent = maxReceived - minReceived > LATE_EVENT_THRESHOLD_MS;
        Long clockSkewMs = views.isEmpty() ? null : minSkew;
        boolean hasConflict = detectConflict(views);

        String asrCloud = latestTranscript(views, "cloud_asr");
        String asrLocal = latestTranscript(views, "local_asr");
        if (asrLocal == null) asrLocal = latestTranscript(views, "local_nlu");
        String replyText = latestReply(views);

        return new TurnFact(
                turnId, sessionId, deviceId, deviceModel, appFlavor, appVersion, configVersion,
                entryType, domain, operationId, startEpochMs, endEpochMs, bucket5m,
                arbiterState, executionState, playbackState, primaryFailure, finalRoute,
                cloudRoute, ttsCacheState, bargeInType,
                lat.ttfrMs, lat.ttfaMs, lat.localNluMs, lat.cloudAsrMs, lat.llmTotalMs,
                lat.llmTtftMs, lat.arbiterWaitMs, lat.ttsSynthMs, lat.ttsStartupMs,
                latencyState, hasLateEvent, badPayload, hasConflict, clockSkewMs,
                asrCloud, asrLocal, replyText, null, 0L, createdAt, updatedAt);
    }

    // ---------------------------------------------------------------------------------
    // Entry type / domain
    // ---------------------------------------------------------------------------------

    private static String resolveEntryType(List<EventView> views) {
        String entryType = "unknown";
        for (EventView v : views) {
            if (!"utterance_start".equals(v.stage) && !"turn_finished".equals(v.stage)) continue;
            String raw = firstNonBlankString(v.payload, "entryType", "entry_type", "source");
            if (raw != null) entryType = normalizeEntryType(raw);
        }
        return entryType;
    }

    static String normalizeEntryType(String raw) {
        String value = lower(trim(raw));
        if (value == null) return "unknown";
        return VALID_ENTRY_TYPES.contains(value) ? value : "unknown";
    }

    private static String resolveDomain(List<EventView> views) {
        // 1. explicit event.domain column (latest known domain wins, skipping "unknown")
        for (int i = views.size() - 1; i >= 0; i--) {
            EventView v = views.get(i);
            String resolved = canonicalKnownDomain(v.row.domain());
            if (resolved != null) return resolved;
        }
        // 2. latest execute event: payload.intent "<prefix>/<intent>" (an optional leading
        //    slash is tolerated) or that event's payload.domain.
        for (int i = views.size() - 1; i >= 0; i--) {
            EventView v = views.get(i);
            if (!"execute".equals(v.stage)) continue;
            String intent = string(v.payload.get("intent"));
            if (intent != null) {
                String rest = intent.trim();
                if (rest.startsWith("/")) rest = rest.substring(1);
                int slash = rest.indexOf('/');
                if (slash >= 0) rest = rest.substring(0, slash);
                String resolved = canonicalKnownDomain(rest);
                if (resolved != null) return resolved;
            }
            String resolved = canonicalKnownDomain(string(v.payload.get("domain")));
            if (resolved != null) return resolved;
        }
        return "unknown";
    }

    private static String canonicalKnownDomain(String raw) {
        String value = lower(trim(raw));
        if (value == null || "unknown".equals(value)) return null;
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

    private static String normalizeFlavor(String raw) {
        String value = lower(trim(raw));
        if (value == null) return "unknown";
        return TelemetrySchemaV2.normalizeFlavor(value);
    }

    private static String normalizeDomain(String raw) {
        String value = lower(trim(raw));
        if (value == null) return "unknown";
        return TelemetrySchemaV2.normalizeDomain(value);
    }

    // ---------------------------------------------------------------------------------
    // Latency
    // ---------------------------------------------------------------------------------

    private static boolean isVadEnd(EventView v) {
        return "vad_end".equals(v.stage)
                || ("vad".equals(v.stage) && "end".equalsIgnoreCase(v.row.phase()));
    }

    private static boolean isAppliedExecute(EventView v) {
        // Effective result = first non-blank of row.result, payload.result, payload.event.
        String effective = firstNonBlank(v.row.result(), string(v.payload.get("result")),
                string(v.payload.get("event")));
        return "applied".equals(lower(trim(effective)));
    }

    private static Long minMono(List<EventView> views, String stage) {
        Long min = null;
        for (EventView v : views) {
            if (stage.equals(v.stage)) min = min(min, v.row.deviceMonoMs());
        }
        return min;
    }

    private static Long min(Long a, Long b) {
        if (b == null) return a;
        return a == null ? b : Math.min(a, b);
    }

    private static Long difference(Long candidateMono, Long anchorMono) {
        if (candidateMono == null || anchorMono == null) return null;
        return candidateMono - anchorMono;
    }

    private static Long resolveCloudAsrMs(List<EventView> views) {
        for (EventView v : views) {
            if ("cloud_asr".equals(v.stage) && v.row.durationMs() != null) return v.row.durationMs();
        }
        // Fallback: for each cloud_asr end, find the nearest preceding start (same span id
        // preferred when present) and use epoch timestamps first, monotonic clocks second.
        for (int i = 0; i < views.size(); i++) {
            EventView end = views.get(i);
            if (!"cloud_asr".equals(end.stage) || !"end".equalsIgnoreCase(end.row.phase())) continue;
            List<EventView> prior = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                EventView candidate = views.get(j);
                if (!"cloud_asr".equals(candidate.stage)
                        || !"start".equalsIgnoreCase(candidate.row.phase())) continue;
                prior.add(candidate);
            }
            if (prior.isEmpty()) continue;
            if (notBlank(end.row.spanId())) {
                List<EventView> sameSpan = new ArrayList<>();
                for (EventView candidate : prior) {
                    if (end.row.spanId().equals(candidate.row.spanId())) sameSpan.add(candidate);
                }
                if (!sameSpan.isEmpty()) prior = sameSpan;
            }
            EventView start = prior.get(prior.size() - 1);
            return end.row.eventEpochMs() - start.row.eventEpochMs();
        }
        return null;
    }

    /** Mutable latency holder used to validate and null out every out-of-range dimension. */
    private static final class Latency {
        Long ttfrMs;
        Long ttfaMs;
        Long localNluMs;
        Long cloudAsrMs;
        Long llmTotalMs;
        Long llmTtftMs;
        Long arbiterWaitMs;
        Long ttsSynthMs;
        Long ttsStartupMs;

        Latency(Long ttfrMs, Long ttfaMs, Long localNluMs, Long cloudAsrMs, Long llmTotalMs,
                Long llmTtftMs, Long arbiterWaitMs, Long ttsSynthMs, Long ttsStartupMs) {
            this.ttfrMs = ttfrMs;
            this.ttfaMs = ttfaMs;
            this.localNluMs = localNluMs;
            this.cloudAsrMs = cloudAsrMs;
            this.llmTotalMs = llmTotalMs;
            this.llmTtftMs = llmTtftMs;
            this.arbiterWaitMs = arbiterWaitMs;
            this.ttsSynthMs = ttsSynthMs;
            this.ttsStartupMs = ttsStartupMs;
        }

        boolean validate(long max) {
            boolean invalid = false;
            Long[] values = {ttfrMs, ttfaMs, localNluMs, cloudAsrMs, llmTotalMs, llmTtftMs,
                    arbiterWaitMs, ttsSynthMs, ttsStartupMs};
            for (int i = 0; i < values.length; i++) {
                Long v = values[i];
                if (v != null && (v < 0 || v > max)) {
                    values[i] = null;
                    invalid = true;
                }
            }
            ttfrMs = values[0];
            ttfaMs = values[1];
            localNluMs = values[2];
            cloudAsrMs = values[3];
            llmTotalMs = values[4];
            llmTtftMs = values[5];
            arbiterWaitMs = values[6];
            ttsSynthMs = values[7];
            ttsStartupMs = values[8];
            return invalid;
        }
    }

    // ---------------------------------------------------------------------------------
    // States
    // ---------------------------------------------------------------------------------

    private static String classifyArbiter(List<EventView> views) {
        String best = null;
        int bestRank = Integer.MAX_VALUE;
        for (EventView v : views) {
            if (!"device_arbiter".equals(v.stage)) continue;
            String candidate = arbiterClass(v);
            int rank = switch (candidate) {
                case "failed" -> 0;
                case "fallback" -> 1;
                case "routed" -> 2;
                default -> 3;
            };
            if (rank < bestRank) {
                bestRank = rank;
                best = candidate;
            }
        }
        return best == null ? "absent" : best;
    }

    private static String arbiterClass(EventView v) {
        String reasons = reasons(v);
        if (contains(reasons, "both_failed")) return "failed";
        if (contains(reasons, "cloud_timeout")) return "fallback";
        String route = lower(trim(string(v.payload.get("route"))));
        if ("local".equals(route) || "cloud".equals(route)
                || contains(reasons, "cloud_won") || contains(reasons, "local_priority")) {
            return "routed";
        }
        return "unknown";
    }

    private static String classifyFinalRoute(List<EventView> views) {
        String best = null;
        int bestRank = Integer.MAX_VALUE;
        for (EventView v : views) {
            if (!"device_arbiter".equals(v.stage)) continue;
            String candidate = finalRouteClass(v);
            if (candidate == null) continue;
            int rank = switch (candidate) {
                case "both_failed" -> 0;
                case "local_fallback_timeout" -> 1;
                case "local_fallback_offline" -> 2;
                case "local_priority" -> 3;
                default -> 4;
            };
            if (rank < bestRank) {
                bestRank = rank;
                best = candidate;
            }
        }
        return best == null ? "absent" : best;
    }

    private static String finalRouteClass(EventView v) {
        String reasons = reasons(v);
        String route = lower(trim(string(v.payload.get("route"))));
        if (contains(reasons, "both_failed")) return "both_failed";
        if (contains(reasons, "cloud_timeout")) return "local_fallback_timeout";
        if (contains(reasons, "offline")
                && (contains(reasons, "local") || contains(reasons, "fallback")
                    || "local".equals(route))) {
            return "local_fallback_offline";
        }
        if ("local".equals(route) && contains(reasons, "priority")) return "local_priority";
        if ("cloud".equals(route) || contains(reasons, "cloud_won")) return "cloud_won";
        if ("local".equals(route)) return "local_priority";
        return null;
    }

    private static String classifyExecution(List<EventView> views) {
        boolean any = false;
        String best = null;
        int bestRank = Integer.MAX_VALUE;
        for (EventView v : views) {
            if (!"execute".equals(v.stage)) continue;
            any = true;
            for (String token : statusTokens(v)) {
                if (!EXECUTION_RANK.contains(token)) continue;
                int rank = rankOf(EXECUTION_RANK, token);
                if (rank < bestRank) {
                    bestRank = rank;
                    best = token;
                }
            }
        }
        if (best != null) return best;
        return any ? "unknown" : "absent";
    }

    private static String classifyPlayback(List<EventView> views) {
        boolean any = false;
        String best = null;
        int bestRank = Integer.MAX_VALUE;
        for (EventView v : views) {
            String candidate = playbackClass(v);
            if (candidate == null) continue;
            any = true;
            int rank = switch (candidate) {
                case "failed" -> 0;
                case "interrupted" -> 1;
                case "completed" -> 2;
                case "unknown" -> 3;
                default -> 4; // pending
            };
            if (rank < bestRank) {
                bestRank = rank;
                best = candidate;
            }
        }
        if (best != null) return best;
        return any ? "unknown" : "absent";
    }

    /** Returns failed/completed/unknown for tts_play_end, interrupted, pending, or null. */
    private static String playbackClass(EventView v) {
        switch (v.stage) {
            case "tts_play_end": {
                Set<String> tokens = statusTokens(v);
                if (tokens.contains("failed")) return "failed";
                if (tokens.contains("completed")) return "completed";
                return "unknown";
            }
            case "tts_play_interrupted":
                return "interrupted";
            case "tts_play_request":
            case "tts_play_start":
                return "pending";
            default:
                return null;
        }
    }

    private static String classifyCloudRoute(List<EventView> views) {
        Set<String> routes = new LinkedHashSet<>();
        for (EventView v : views) {
            if (!CLOUD_ARBITER_STAGES.contains(v.stage)) continue;
            String route = lower(trim(string(v.payload.get("route"))));
            if (route != null) routes.add(route);
        }
        if (routes.isEmpty()) return "absent";
        if (routes.size() > 1) return "multiple";
        String only = routes.iterator().next();
        return VALID_CLOUD_ROUTES.contains(only) ? only : "other";
    }

    private static boolean hasTerminalTimeout(List<EventView> views) {
        for (EventView v : views) {
            if (!TERMINAL_TIMEOUT_STAGES.contains(v.stage)) continue;
            for (String value : statusTokens(v)) {
                if (value.contains("timeout") || value.contains("timed_out")
                        || value.contains("disconnected")) {
                    return true;
                }
            }
            String reason = lower(string(v.payload.get("reason")));
            if (reason != null && (reason.contains("timeout") || reason.contains("timed_out")
                    || reason.contains("disconnected"))) {
                return true;
            }
            String rowReason = lower(v.row.reason());
            if (rowReason != null && (rowReason.contains("timeout")
                    || rowReason.contains("timed_out") || rowReason.contains("disconnected"))) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------------
    // Data quality
    // ---------------------------------------------------------------------------------

    private static boolean detectConflict(List<EventView> views) {
        // Mirrors the audit tool: (a) tts_play_end result (row.result, else payload.result)
        // vs payload.event disagreement, and (b) distinct terminal outcomes for one stage.
        Map<String, Set<String>> terminal = new HashMap<>();
        for (EventView v : views) {
            switch (v.stage) {
                case "tts_play_end": {
                    String resultText = firstNonBlank(v.row.result(), string(v.payload.get("result")));
                    String eventText = string(v.payload.get("event"));
                    if (notBlank(resultText) && notBlank(eventText)
                            && !resultText.trim().equalsIgnoreCase(eventText.trim())) {
                        return true;
                    }
                    Set<String> values = new HashSet<>();
                    addToken(values, v.row.result());
                    addToken(values, string(v.payload.get("result")));
                    addToken(values, eventText);
                    Set<String> tokens = terminal.computeIfAbsent("tts_play_end", k -> new HashSet<>());
                    if (values.contains("failed")) tokens.add("failed");
                    if (values.contains("completed")) tokens.add("completed");
                    if (!values.contains("failed") && !values.contains("completed")) tokens.add("unknown");
                    break;
                }
                case "execute": {
                    Set<String> tokens = terminal.computeIfAbsent("execute", k -> new HashSet<>());
                    for (String raw : new String[]{v.row.result(), string(v.payload.get("result")),
                            string(v.payload.get("event"))}) {
                        String token = lower(trim(raw));
                        if (token != null && (EXECUTION_RANK.contains(token) || "unknown".equals(token))) {
                            tokens.add(token);
                        }
                    }
                    break;
                }
                case "device_arbiter":
                    terminal.computeIfAbsent("device_arbiter", k -> new HashSet<>()).add(arbiterClass(v));
                    break;
                case "cloud_arbiter": {
                    String route = lower(trim(string(v.payload.get("route"))));
                    if (route != null && !route.isEmpty()) {
                        terminal.computeIfAbsent("cloud_arbiter", k -> new HashSet<>()).add(route);
                    }
                    break;
                }
                case "turn_finished": {
                    String token = lower(trim(firstNonBlank(v.row.result(),
                            string(v.payload.get("result")), string(v.payload.get("event")),
                            v.row.reason(), string(v.payload.get("reason")))));
                    if (token != null && !token.isEmpty()) {
                        terminal.computeIfAbsent("turn_finished", k -> new HashSet<>()).add(token);
                    }
                    break;
                }
                default:
                    break;
            }
        }
        for (Set<String> tokens : terminal.values()) {
            if (tokens.size() > 1) return true;
        }
        return false;
    }

    private static String latestTranscript(List<EventView> views, String stage) {
        return latestText(views, stage, "text", "transcript", "asrText");
    }

    private static String latestReply(List<EventView> views) {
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

    private static String latestText(List<EventView> views, String stage, String... keys) {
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

    // ---------------------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------------------

    private static String reasons(EventView v) {
        return lower(joinNonBlank(v.row.reason(), string(v.payload.get("reason"))));
    }

    private static String joinNonBlank(String a, String b) {
        if (!notBlank(a)) return notBlank(b) ? b : "";
        return notBlank(b) ? a + " " + b : a;
    }

    /** Normalized status evidence: row.result, payload.result, payload.event. */
    private static Set<String> statusTokens(EventView v) {
        Set<String> tokens = new LinkedHashSet<>();
        addToken(tokens, v.row.result());
        addToken(tokens, string(v.payload.get("result")));
        addToken(tokens, string(v.payload.get("event")));
        return tokens;
    }

    private static void addToken(Set<String> tokens, String raw) {
        String token = lower(trim(raw));
        if (token != null) tokens.add(token);
    }

    private static String firstOf(Set<String> tokens) {
        return tokens.isEmpty() ? null : tokens.iterator().next();
    }

    private static int rankOf(Set<String> order, String token) {
        int i = 0;
        for (String s : order) {
            if (s.equals(token)) return i;
            i++;
        }
        return Integer.MAX_VALUE;
    }

    private static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.contains(needle);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    private static String firstNonBlankString(Map<String, Object> payload, String... keys) {
        for (String key : keys) {
            Object value = payload.get(key);
            if (value instanceof String s && !s.isBlank()) return s;
        }
        return null;
    }

    private static Long number(Object value) {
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

    private static boolean truthy(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.doubleValue() == 1d;
        if (value instanceof String s) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            return t.equals("1") || t.equals("true") || t.equals("yes");
        }
        return false;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (notBlank(value)) return value;
        }
        return null;
    }

    private static final class EventView {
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
