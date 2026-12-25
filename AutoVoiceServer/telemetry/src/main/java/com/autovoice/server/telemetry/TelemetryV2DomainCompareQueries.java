package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetrySchemaV2;
import com.autovoice.server.telemetry.TelemetryV2QueryService.BadRequest;
import com.autovoice.server.telemetry.TelemetryV2QueryService.Filter;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Quantiles;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Tx;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Where;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.autovoice.server.telemetry.TelemetryV2RowMappers.payload;
import static com.autovoice.server.telemetry.TelemetryV2SqlSupport.*;

/** Navigation domain and slice-comparison read queries extracted from TelemetryV2QueryService. */
final class TelemetryV2DomainCompareQueries {
    private static final Set<String> SUCCESS_LIKE = Set.of("succeeded", "accepted", "handed_off");

    private TelemetryV2DomainCompareQueries() {}

    static Map<String, Object> buildNavigation(ObjectMapper mapper, Tx tx, Filter f) throws SQLException {
        Connection c = tx.c;
        LinkedHashMap<String, NavAgg> aggs = new LinkedHashMap<>();
        for (String op : TelemetrySchemaV2.NAVIGATION_OPERATIONS) aggs.put(op, new NavAgg());

        boolean hasOps = tx.has(OPS);
        Set<String> rateLimited = hasOps ? rateLimitedOperationUids(c, f, tx.has(RAW)) : Set.of();
        if (hasOps) {
            Where w = new Where();
            w.add("domain = 'navigation'");
            w.add("finished_epoch_ms >= ?", f.from());
            w.add("finished_epoch_ms < ?", f.to());
            if (f.device() != null) w.add("device_id = ?", f.device());
            if (f.flavor() != null) w.add("app_flavor = ?", f.flavor());
            if (f.version() != null) w.add("app_version = ?", f.version());
            try (PreparedStatement ps = c.prepareStatement("SELECT operation_uid, turn_id, operation_name, "
                    + "outcome, duration_ms, finished_epoch_ms FROM v2_domain_operations" + w.sql()
                    + " ORDER BY finished_epoch_ms ASC, operation_uid ASC")) {
                bind(ps, w.args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String operationName = rs.getString("operation_name");
                        NavAgg agg = aggs.get(operationName);
                        if (agg == null) continue;
                        String uid = rs.getString("operation_uid");
                        String turnId = rs.getString("turn_id");
                        String outcome = rs.getString("outcome");
                        Long duration = nullableLong(rs, "duration_ms");
                        long finished = rs.getLong("finished_epoch_ms");
                        agg.total++;
                        int oi = TelemetrySchemaV2.NAVIGATION_OUTCOMES.indexOf(outcome);
                        if (oi >= 0) agg.outcomes[oi]++;
                        if (duration != null) agg.durations.add(duration);
                        if (!isSuccessLike(outcome)) {
                            // Rows arrive oldest first, so keeping the tail of the deque yields
                            // the most recent 20 non-success operations.
                            agg.samples.addLast(new NavSample(uid, turnId, outcome, duration, finished));
                            if (agg.samples.size() > 20) agg.samples.removeFirst();
                        }
                        if (rateLimited.contains(uid)) agg.rateLimited++;
                    }
                }
            }
        }

        List<Map<String, Object>> operations = new ArrayList<>();
        for (Map.Entry<String, NavAgg> entry : aggs.entrySet()) {
            String name = entry.getKey();
            NavAgg agg = entry.getValue();
            long successLike = 0;
            LinkedHashMap<String, Object> outcomes = new LinkedHashMap<>();
            for (int i = 0; i < TelemetrySchemaV2.NAVIGATION_OUTCOMES.size(); i++) {
                String outcome = TelemetrySchemaV2.NAVIGATION_OUTCOMES.get(i);
                outcomes.put(outcome, agg.outcomes[i]);
                if (isSuccessLike(outcome)) successLike += agg.outcomes[i];
            }
            List<Long> durations = agg.durations;
            durations.sort(Long::compareTo);
            int n = durations.size();
            Long p50 = n == 0 ? null : durations.get(nearestRankIndex(50, n));
            Long p95 = n == 0 ? null : durations.get(nearestRankIndex(95, n));

            List<NavSample> samples = new ArrayList<>(agg.samples);
            java.util.Collections.reverse(samples);
            List<String> sampleOperationUids = new ArrayList<>();
            List<String> sampleTurnIds = new ArrayList<>();
            List<Map<String, Object>> sampleJson = new ArrayList<>();
            Set<String> seenTurns = new LinkedHashSet<>();
            for (NavSample s : samples) {
                sampleOperationUids.add(s.operationUid());
                if (s.turnId() != null && !s.turnId().isBlank()) seenTurns.add(s.turnId());
                LinkedHashMap<String, Object> sm = new LinkedHashMap<>();
                sm.put("operationUid", s.operationUid());
                sm.put("turnId", s.turnId());
                sm.put("outcome", s.outcome());
                sm.put("durationMs", s.durationMs());
                sm.put("finishedEpochMs", s.finishedEpochMs());
                sampleJson.add(sm);
            }
            sampleTurnIds.addAll(seenTurns);

            LinkedHashMap<String, Object> op = new LinkedHashMap<>();
            op.put("operation", name);
            op.put("total", agg.total);
            op.put("successRate", agg.total == 0 ? null : (double) successLike / (double) agg.total);
            op.put("outcomes", outcomes);
            // failureCount is the explicit "failed" outcome (timeouts are reported separately
            // in timeoutCount); all non-success outcomes still appear in the sample list.
            op.put("failureCount", agg.outcomes[TelemetrySchemaV2.NAVIGATION_OUTCOMES.indexOf("failed")]);
            op.put("timeoutCount", agg.outcomes[TelemetrySchemaV2.NAVIGATION_OUTCOMES.indexOf("timeout")]);
            op.put("rateLimitedCount", agg.rateLimited);
            op.put("p50Ms", p50);
            op.put("p95Ms", p95);
            op.put("sampleTurnIds", sampleTurnIds);
            op.put("sampleOperationUids", sampleOperationUids);
            op.put("samples", sampleJson);
            operations.add(op);
        }

        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("from", f.from());
        out.put("to", f.to());
        out.put("operations", operations);
        out.put("handshakes", handshakes(mapper, c, tx, f));
        return out;
    }

    /** Success-like outcomes: these do not appear in failure samples and count toward successRate. */
    private static boolean isSuccessLike(String outcome) {
        return outcome != null && SUCCESS_LIKE.contains(outcome);
    }

    /** Nearest-rank index for percentile p (50/95) over n sorted values: ceil(p*n)-1. */
    private static int nearestRankIndex(int percentile, int n) {
        int index = (int) (((long) percentile * n + 99L) / 100L - 1L);
        return Math.max(0, Math.min(n - 1, index));
    }

    /**
     * Operation uids that were rate limited. Detection uses the operation outcome plus a
     * correlated EXISTS over raw events linked either by uid (event_uid = operation_uid or
     * payload.operationUid/operation_uid = operation_uid) or, for navigation_operation events
     * without a uid, by the same turn and operation name. Raw looks at lifted result/reason
     * columns and payload.rateLimited / payload.result / payload.outcome / payload.reason.
     */
    private static Set<String> rateLimitedOperationUids(Connection c, Filter f, boolean hasRaw) throws SQLException {
        Where w = new Where();
        w.add("o.domain = 'navigation'");
        w.add("o.finished_epoch_ms >= ?", f.from());
        w.add("o.finished_epoch_ms < ?", f.to());
        if (f.device() != null) w.add("o.device_id = ?", f.device());
        if (f.flavor() != null) w.add("o.app_flavor = ?", f.flavor());
        if (f.version() != null) w.add("o.app_version = ?", f.version());
        String outcomeHit = "lower(COALESCE(o.outcome,'')) LIKE '%rate_limit%' "
                + "OR lower(COALESCE(o.outcome,'')) LIKE '%ratelimit%' "
                + "OR lower(COALESCE(o.outcome,'')) LIKE '%qps%'";
        String rawHit = "";
        if (hasRaw) {
            String link = "(e.event_uid = o.operation_uid "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.operationUid') END) = o.operation_uid "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.operation_uid') END) = o.operation_uid "
                    + "OR (e.stage = 'navigation_operation' AND e.turn_id = o.turn_id AND (e.operation_id = o.operation_name "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.operation') END) = o.operation_name "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.operationName') END) = o.operation_name "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.operation_name') END) = o.operation_name "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.name') END) = o.operation_name)))";
            String hit = "lower(COALESCE(e.result,'')) LIKE '%rate_limit%' "
                    + "OR lower(COALESCE(e.result,'')) LIKE '%ratelimit%' "
                    + "OR lower(COALESCE(e.result,'')) LIKE '%qps%' "
                    + "OR lower(COALESCE(e.reason,'')) LIKE '%rate_limit%' "
                    + "OR lower(COALESCE(e.reason,'')) LIKE '%ratelimit%' "
                    + "OR lower(COALESCE(e.reason,'')) LIKE '%qps%' "
                    + "OR (CASE WHEN json_valid(e.payload_json) THEN ("
                    + "lower(COALESCE(CAST(json_extract(e.payload_json,'$.result') AS TEXT),'')) LIKE '%rate_limit%' "
                    + "OR lower(COALESCE(CAST(json_extract(e.payload_json,'$.result') AS TEXT),'')) LIKE '%qps%' "
                    + "OR lower(COALESCE(CAST(json_extract(e.payload_json,'$.outcome') AS TEXT),'')) LIKE '%rate_limit%' "
                    + "OR lower(COALESCE(CAST(json_extract(e.payload_json,'$.outcome') AS TEXT),'')) LIKE '%qps%' "
                    + "OR lower(COALESCE(CAST(json_extract(e.payload_json,'$.reason') AS TEXT),'')) LIKE '%rate_limit%' "
                    + "OR lower(COALESCE(CAST(json_extract(e.payload_json,'$.reason') AS TEXT),'')) LIKE '%qps%' "
                    + "OR json_extract(e.payload_json,'$.rateLimited') IN (1,'true') "
                    + "OR json_extract(e.payload_json,'$.rate_limited') IN (1,'true')) ELSE 0 END)";
            rawHit = " OR EXISTS (SELECT 1 FROM v2_raw_events e WHERE " + link + " AND (" + hit + "))";
        }
        Set<String> out = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT o.operation_uid FROM v2_domain_operations o"
                + w.sql() + " AND (" + outcomeHit + rawHit + ")")) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static Map<String, Object> handshakes(ObjectMapper mapper, Connection c, Tx tx, Filter f) throws SQLException {
        long proposal = 0, legacy = 0, declined = 0;
        if (tx.has(RAW)) {
            Where w = new Where();
            w.add("stage = 'navigation_handshake'");
            w.add("event_epoch_ms >= ?", f.from());
            w.add("event_epoch_ms < ?", f.to());
            if (f.device() != null) w.add("device_id = ?", f.device());
            if (f.flavor() != null) w.add("app_flavor = ?", f.flavor());
            if (f.version() != null) w.add("app_version = ?", f.version());
            try (PreparedStatement ps = c.prepareStatement("SELECT payload_json, result FROM v2_raw_events"
                    + w.sql())) {
                bind(ps, w.args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> payload = payload(mapper, rs.getString("payload_json"), true);
                        String protocol = text(payload.get("protocol"));
                        String result = text(payload.get("result"));
                        if (result == null) result = rs.getString("result");
                        String decision = text(payload.get("decision"));
                        if (isDeclined(result) || isDeclined(decision)) {
                            declined++;
                        } else if ("navigation_proposal_v1".equals(protocol)
                                || (protocol == null && "navigation_proposal_v1".equals(result))) {
                            proposal++;
                        } else {
                            // protocol=legacy and legacy/other non-protocol result values all
                            // land in the legacy bucket (the contract's default).
                            legacy++;
                        }
                    }
                }
            }
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("navigation_proposal_v1", proposal);
        out.put("legacy", legacy);
        out.put("declined", declined);
        return out;
    }

    private static boolean isDeclined(String value) {
        return "declined".equalsIgnoreCase(value) || "rejected".equalsIgnoreCase(value);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static final class NavAgg {
        long total;
        long rateLimited;
        final long[] outcomes = new long[TelemetrySchemaV2.NAVIGATION_OUTCOMES.size()];
        final List<Long> durations = new ArrayList<>();
        final ArrayDeque<NavSample> samples = new ArrayDeque<>();
    }

    private record NavSample(String operationUid, String turnId, String outcome, Long durationMs,
                             long finishedEpochMs) {}


    static Map<String, Object> buildCompare(Tx tx, long from, long to, String leftSpec, String rightSpec,
                                            Spec leftSpecParsed, Spec rightSpecParsed) throws SQLException {
        SliceResult left = slice(tx, from, to, leftSpecParsed);
        SliceResult right = slice(tx, from, to, rightSpecParsed);
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("left", leftJson(leftSpec, left));
        out.put("right", rightJson(rightSpec, right));
        out.put("rows", compareRows(left, right));
        out.put("comparability", comparability(left, right));
        return out;
    }

    /**
     * Distribution comparability: counts are unconditional on the other side (no zero-fill);
     * each side's shares are normalized by that side's n. A gap of more than 20 percentage
     * points in any entry or device category makes the slices non-comparable.
     */
    private static Map<String, Object> comparability(SliceResult left, SliceResult right) {
        List<String> warnings = new ArrayList<>();
        if (left.n < 20 || right.n < 20) warnings.add("小样本（n<20），仅供描述性参考");
        boolean stratified = false;
        stratified |= sharesDifferBeyond20(left.entryDist, right.entryDist, left.n, right.n);
        stratified |= sharesDifferBeyond20(left.deviceDist, right.deviceDist, left.n, right.n);
        if (stratified) warnings.add("样本分层不可比，仅供描述性参考");

        LinkedHashMap<String, Object> leftDistribution = new LinkedHashMap<>();
        leftDistribution.put("entry", left.entryDist);
        leftDistribution.put("device", left.deviceDist);
        LinkedHashMap<String, Object> rightDistribution = new LinkedHashMap<>();
        rightDistribution.put("entry", right.entryDist);
        rightDistribution.put("device", right.deviceDist);

        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("comparable", warnings.isEmpty());
        out.put("warnings", warnings);
        out.put("leftDistribution", leftDistribution);
        out.put("rightDistribution", rightDistribution);
        return out;
    }

    private static boolean sharesDifferBeyond20(Map<String, Long> left, Map<String, Long> right,
                                                long leftN, long rightN) {
        Set<String> keys = new LinkedHashSet<>(left.keySet());
        keys.addAll(right.keySet());
        for (String key : keys) {
            double ls = leftN == 0 ? 0.0 : (double) left.getOrDefault(key, 0L) / (double) leftN;
            double rs = rightN == 0 ? 0.0 : (double) right.getOrDefault(key, 0L) / (double) rightN;
            if (Math.abs(ls - rs) > 0.20 + 1e-9) return true;
        }
        return false;
    }

    private static SliceResult slice(Tx tx, long from, long to, Spec spec) throws SQLException {
        SliceResult s = new SliceResult();
        if (!tx.has(FACTS)) return s;
        Connection c = tx.c;
        Where w = new Where();
        w.add("start_epoch_ms >= ?", from);
        w.add("start_epoch_ms < ?", to);
        w.add(spec.column() + " = ?", spec.value());
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*), "
                + "COALESCE(SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN final_route = 'local_priority' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN tts_cache_state = 'hit' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN tts_cache_state = 'miss' THEN 1 ELSE 0 END),0) "
                + "FROM v2_turn_facts" + w.sql())) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    s.n = rs.getLong(1);
                    s.abnormal = rs.getLong(2);
                    s.localDirect = rs.getLong(3);
                    s.cacheHit = rs.getLong(4);
                    s.cacheMiss = rs.getLong(5);
                }
            }
        }
        s.ttfr = quantiles(c, "ttfr_ms", w, true);
        s.ttfa = quantiles(c, "ttfa_ms", w, true);
        s.entryDist = distribution(c, w, "entry_type", TelemetrySchemaV2.ENTRY_TYPES);
        s.deviceDist = distribution(c, w, "device_id", null);
        return s;
    }

    private static LinkedHashMap<String, Long> distribution(Connection c, Where w, String column,
                                                            List<String> preferredOrder) throws SQLException {
        LinkedHashMap<String, Long> raw = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT " + column + ", count(*) FROM v2_turn_facts"
                + w.sql() + " GROUP BY " + column + " ORDER BY " + column)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) raw.put(nullToEmpty(rs.getString(1)), rs.getLong(2));
            }
        }
        if (preferredOrder == null) return raw;
        LinkedHashMap<String, Long> ordered = new LinkedHashMap<>();
        for (String key : preferredOrder) if (raw.containsKey(key)) ordered.put(key, raw.get(key));
        for (Map.Entry<String, Long> e : raw.entrySet()) {
            if (!ordered.containsKey(e.getKey())) ordered.put(e.getKey(), e.getValue());
        }
        return ordered;
    }

    private static Map<String, Object> leftJson(String rawSpec, SliceResult s) {
        return sliceJson(rawSpec, s);
    }

    private static Map<String, Object> rightJson(String rawSpec, SliceResult s) {
        return sliceJson(rawSpec, s);
    }

    private static Map<String, Object> sliceJson(String rawSpec, SliceResult s) {
        LinkedHashMap<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalTurns", s.n);
        metrics.put("abnormalTurns", s.abnormal);
        metrics.put("abnormalRate", rate(s.abnormal, s.n));
        metrics.put("ttfrN", s.ttfr.count());
        metrics.put("ttfrP50Ms", s.ttfr.p50());
        metrics.put("ttfrP95Ms", s.ttfr.p95());
        metrics.put("ttfaN", s.ttfa.count());
        metrics.put("ttfaP50Ms", s.ttfa.p50());
        metrics.put("ttfaP95Ms", s.ttfa.p95());
        metrics.put("localDirectRate", rate(s.localDirect, s.n));
        long cacheN = s.cacheHit + s.cacheMiss;
        metrics.put("cacheHitRate", rate(s.cacheHit, cacheN));
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("spec", rawSpec);
        out.put("n", s.n);
        out.put("metrics", metrics);
        return out;
    }

    private static Double rate(long numerator, long denominator) {
        return denominator == 0 ? null : (double) numerator / (double) denominator;
    }

    private static List<Map<String, Object>> compareRows(SliceResult left, SliceResult right) {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(compareRow("abnormalRate", "明确异常率", rate(left.abnormal, left.n),
                rate(right.abnormal, right.n), left.n, right.n));
        rows.add(compareRow("ttfrP50Ms", "首反馈 P50", left.ttfr.p50(), right.ttfr.p50(),
                left.ttfr.count(), right.ttfr.count()));
        rows.add(compareRow("ttfrP95Ms", "首反馈 P95", left.ttfr.p95(), right.ttfr.p95(),
                left.ttfr.count(), right.ttfr.count()));
        rows.add(compareRow("ttfaP50Ms", "首音 P50", left.ttfa.p50(), right.ttfa.p50(),
                left.ttfa.count(), right.ttfa.count()));
        rows.add(compareRow("ttfaP95Ms", "首音 P95", left.ttfa.p95(), right.ttfa.p95(),
                left.ttfa.count(), right.ttfa.count()));
        rows.add(compareRow("localDirectRate", "本地直出率", rate(left.localDirect, left.n),
                rate(right.localDirect, right.n), left.n, right.n));
        rows.add(compareRow("cacheHitRate", "缓存命中率", rate(left.cacheHit, left.cacheHit + left.cacheMiss),
                rate(right.cacheHit, right.cacheHit + right.cacheMiss),
                left.cacheHit + left.cacheMiss, right.cacheHit + right.cacheMiss));
        return rows;
    }

    private static Map<String, Object> compareRow(String key, String label, Object left, Object right,
                                                  long leftN, long rightN) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("key", key);
        row.put("label", label);
        row.put("left", left);
        row.put("right", right);
        Object delta = null;
        if (left instanceof Long l && right instanceof Long r) delta = l - r;
        else if (left instanceof Number l && right instanceof Number r) delta = l.doubleValue() - r.doubleValue();
        row.put("delta", delta);
        row.put("leftN", leftN);
        row.put("rightN", rightN);
        return row;
    }

    private static final class SliceResult {
        long n, abnormal, localDirect, cacheHit, cacheMiss;
        Quantiles ttfr = Quantiles.EMPTY;
        Quantiles ttfa = Quantiles.EMPTY;
        LinkedHashMap<String, Long> entryDist = new LinkedHashMap<>();
        LinkedHashMap<String, Long> deviceDist = new LinkedHashMap<>();
    }

    record Spec(String field, String value, String column) {
        static Spec parse(String raw, String paramName) {
            if (raw == null) throw new BadRequest(paramName + " is required");
            int colon = raw.indexOf(':');
            int equals = raw.indexOf('=');
            int pos;
            if (colon < 0) pos = equals;
            else if (equals < 0) pos = colon;
            else pos = Math.min(colon, equals);
            if (pos <= 0 || pos >= raw.length() - 1) {
                throw new BadRequest("invalid " + paramName + ": expected <field>:<value>");
            }
            String field = raw.substring(0, pos).trim();
            String value = raw.substring(pos + 1).trim();
            if (value.isEmpty()) throw new BadRequest("invalid " + paramName + ": empty value");
            return switch (field) {
                case "flavor" -> {
                    requireEnum(paramName, field, value, TelemetrySchemaV2.APP_FLAVORS);
                    yield new Spec(field, value, "app_flavor");
                }
                case "version" -> new Spec(field, value, "app_version");
                case "entry" -> {
                    requireEnum(paramName, field, value, TelemetrySchemaV2.ENTRY_TYPES);
                    yield new Spec(field, value, "entry_type");
                }
                case "device" -> new Spec(field, value, "device_id");
                case "domain" -> {
                    requireEnum(paramName, field, value, TelemetrySchemaV2.DOMAINS);
                    yield new Spec(field, value, "domain");
                }
                default -> throw new BadRequest("unsupported " + paramName + " field: " + field);
            };
        }

        private static void requireEnum(String paramName, String field, String value, List<String> allowed) {
            if (!allowed.contains(value)) {
                throw new BadRequest("invalid " + paramName + " value for " + field + ": " + value);
            }
        }
    }
}
