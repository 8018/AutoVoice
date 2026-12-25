package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetrySchemaV2;
import com.autovoice.server.telemetry.TelemetryV2QueryService.Filter;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.BucketCounts;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.FactTotals;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Quantiles;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Tx;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Where;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.autovoice.server.telemetry.TelemetryV2SqlSupport.*;

/** Overview and Trends read queries extracted from TelemetryV2QueryService. */
final class TelemetryV2OverviewQueries {
    private static final String[] LATENCY_KEYS = {
            "ttfr", "ttfa", "localNluMs", "cloudAsrMs", "llmTotalMs", "llmTtftMs",
            "arbiterWaitMs", "ttsSynthMs", "ttsStartupMs"};
    private static final String[] LATENCY_COLUMNS = {
            "ttfr_ms", "ttfa_ms", "local_nlu_ms", "cloud_asr_ms", "llm_total_ms", "llm_ttft_ms",
            "arbiter_wait_ms", "tts_synth_ms", "tts_startup_ms"};

    private TelemetryV2OverviewQueries() {}

    static Map<String, Object> buildOverview(Clock clock, Tx tx, Filter f, boolean comparePrev) throws SQLException {
        Connection c = tx.c;
        long asOf = clock.millis();
        boolean facts = tx.has(FACTS);
        Where w = factsWhere(f);

        FactTotals totals = facts ? factTotals(c, w) : FactTotals.EMPTY;
        Map<String, Long> failureCounts = facts ? groupCounts(c, "primary_failure", w) : Map.of();
        Map<String, Long> routeCounts = facts ? groupCounts(c, "final_route", w) : Map.of();
        Map<String, Long> cloudRouteCounts = facts ? groupCounts(c, "cloud_route", w) : Map.of();
        Map<String, Long> cacheCounts = facts ? groupCounts(c, "tts_cache_state", w) : Map.of();
        Map<String, Long> bargeCounts = facts ? groupCounts(c, "barge_in_type", w) : Map.of();
        Map<String, Long> entryCounts = facts ? groupCounts(c, "entry_type", w) : Map.of();
        Map<String, Long> flavorCounts = facts ? groupCounts(c, "app_flavor", w) : Map.of();

        LinkedHashMap<String, Object> latency = new LinkedHashMap<>();
        Long currentTtfrP95 = null;
        Long currentTtfaP95 = null;
        for (int i = 0; i < LATENCY_KEYS.length; i++) {
            Quantiles q = facts ? quantiles(c, LATENCY_COLUMNS[i], w, true) : Quantiles.EMPTY;
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("count", q.count());
            item.put("p50Ms", q.p50());
            item.put("p95Ms", q.p95());
            item.put("p99Ms", q.p99());
            if (i < 2) item.put("invalidCount", totals.invalidLatency());
            latency.put(LATENCY_KEYS[i], item);
            if (i == 0) currentTtfrP95 = q.p95();
            if (i == 1) currentTtfaP95 = q.p95();
        }

        LinkedHashMap<String, Object> routes = filled(routeCounts, "cloud_won", "local_priority",
                "local_fallback_timeout", "local_fallback_offline", "both_failed", "absent");
        LinkedHashMap<String, Object> cloudRoutes = filled(cloudRouteCounts, "llm", "nlu-traditional",
                "skill", "safety", "multiple", "other", "absent");
        LinkedHashMap<String, Object> cache = filled(cacheCounts, "hit", "miss", "mixed", "absent");
        long cacheHit = cacheCounts.getOrDefault("hit", 0L);
        long cacheMiss = cacheCounts.getOrDefault("miss", 0L);
        cache.put("hitRate", cacheHit + cacheMiss == 0 ? null
                : (double) cacheHit / ((double) cacheHit + (double) cacheMiss));

        // domains: only domains that appear in the window, ordered by the schema's fixed order.
        LinkedHashMap<String, Object> domains = new LinkedHashMap<>();
        if (facts) {
            Map<String, long[]> domainAgg = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT domain, count(*), "
                    + "COALESCE(SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END),0) "
                    + "FROM v2_turn_facts" + w.sql() + " GROUP BY domain")) {
                bind(ps, w.args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) domainAgg.put(nullToEmpty(rs.getString(1)),
                            new long[]{rs.getLong(2), rs.getLong(3)});
                }
            }
            Map<Object, Quantiles> domainTtfr = groupedQuantiles(c, "domain", "ttfr_ms", w, true);
            Map<Object, Quantiles> domainTtfa = groupedQuantiles(c, "domain", "ttfa_ms", w, true);
            List<String> ordered = new ArrayList<>();
            for (String d : TelemetrySchemaV2.DOMAINS) if (domainAgg.containsKey(d)) ordered.add(d);
            for (String d : domainAgg.keySet()) if (!ordered.contains(d)) ordered.add(d);
            for (String d : ordered) {
                long[] agg = domainAgg.get(d);
                long total = agg[0];
                long abnormal = agg[1];
                Quantiles tq = domainTtfr.get(d);
                Quantiles aq = domainTtfa.get(d);
                LinkedHashMap<String, Object> item = new LinkedHashMap<>();
                item.put("total", total);
                item.put("abnormal", abnormal);
                item.put("successRate", total == 0 ? null : (double) (total - abnormal) / (double) total);
                item.put("ttfrP95Ms", tq == null ? null : tq.p95());
                item.put("ttfaP95Ms", aq == null ? null : aq.p95());
                domains.put(d, item);
            }
        }

        Quantiles skew = facts ? quantiles(c, "clock_skew_ms", w, false) : Quantiles.EMPTY;
        LinkedHashMap<String, Object> dataQuality = new LinkedHashMap<>();
        dataQuality.put("missingEndTurns", totals.missingEnd());
        dataQuality.put("badPayloadTurns", totals.badPayload());
        dataQuality.put("lateEventTurns", totals.lateEvent());
        dataQuality.put("clockSkewP50Ms", skew.p50());
        dataQuality.put("clockSkewP95Ms", skew.p95());

        // Completeness: health rows are 5-minute aggregates, so include every bucket that
        // overlaps [from,to): bucket_5m >= floor(from/5m)*5m and bucket_5m < ceil(to/5m)*5m.
        // The table has only device_id / app_flavor dimensions; version, entry and domain
        // filters cannot be applied to it and therefore do not narrow these sums.
        long seqDelta = 0, droppedJson = 0, droppedAudio = 0;
        if (tx.has(HEALTH)) {
            Where hw = new Where();
            hw.add("bucket_5m >= ?", floorToBucket(f.from()));
            hw.add("bucket_5m < ?", ceilToBucket(f.to()));
            if (f.device() != null) hw.add("device_id = ?", f.device());
            if (f.flavor() != null) hw.add("app_flavor = ?", f.flavor());
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(SUM(seq_delta),0), "
                    + "COALESCE(SUM(dropped_json),0), COALESCE(SUM(dropped_audio),0) "
                    + "FROM v2_device_ingest_health" + hw.sql())) {
                bind(ps, hw.args);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        seqDelta = rs.getLong(1);
                        droppedJson = rs.getLong(2);
                        droppedAudio = rs.getLong(3);
                    }
                }
            }
        }
        LinkedHashMap<String, Object> completeness = new LinkedHashMap<>();
        completeness.put("receivedTurns", totals.total());
        completeness.put("seqDelta", seqDelta);
        completeness.put("droppedJson", droppedJson);
        completeness.put("droppedAudio", droppedAudio);
        long denominator = seqDelta + droppedJson;
        completeness.put("rate", denominator <= 0 ? null
                : Math.min(1.0, (double) totals.total() / (double) denominator));

        // Filter options come from the current window's facts, independent of the other
        // dimension filters so the UI can offer every value available in that time range.
        List<String> devices = List.of();
        List<String> versions = List.of();
        List<String> flavors = List.of();
        if (facts) {
            Where aw = new Where();
            aw.add("start_epoch_ms >= ?", f.from());
            aw.add("start_epoch_ms < ?", f.to());
            devices = distinctValues(c, "device_id", aw);
            versions = distinctValues(c, "app_version", aw);
            List<String> foundFlavors = distinctValues(c, "app_flavor", aw);
            List<String> orderedFlavors = new ArrayList<>();
            for (String fl : TelemetrySchemaV2.APP_FLAVORS) {
                if (foundFlavors.contains(fl)) orderedFlavors.add(fl);
            }
            for (String fl : foundFlavors) if (!orderedFlavors.contains(fl)) orderedFlavors.add(fl);
            flavors = orderedFlavors;
        }
        LinkedHashMap<String, Object> availableFilters = new LinkedHashMap<>();
        availableFilters.put("devices", devices);
        availableFilters.put("versions", versions);
        availableFilters.put("flavors", flavors);

        Object comparison = null;
        if (comparePrev) {
            long span = f.to() - f.from();
            Filter previous = new Filter(f.from() - span, f.from(), f.flavor(), f.version(), f.entry(),
                    f.device(), f.domain());
            long previousTotal = 0, previousAbnormal = 0;
            Long previousTtfrP95 = null, previousTtfaP95 = null;
            if (facts) {
                Where pw = factsWhere(previous);
                FactTotals pt = factTotals(c, pw);
                previousTotal = pt.total();
                previousAbnormal = pt.abnormal();
                previousTtfrP95 = quantiles(c, "ttfr_ms", pw, true).p95();
                previousTtfaP95 = quantiles(c, "ttfa_ms", pw, true).p95();
            }
            Double abnormalRate = totals.total() == 0 ? null
                    : (double) totals.abnormal() / (double) totals.total();
            Double previousAbnormalRate = previousTotal == 0 ? null
                    : (double) previousAbnormal / (double) previousTotal;
            LinkedHashMap<String, Object> cmp = new LinkedHashMap<>();
            cmp.put("previousTotalTurns", previousTotal);
            cmp.put("previousAbnormalTurns", previousAbnormal);
            cmp.put("previousAbnormalRate", previousAbnormalRate);
            cmp.put("abnormalRateDelta", abnormalRate == null || previousAbnormalRate == null ? null
                    : abnormalRate - previousAbnormalRate);
            cmp.put("currentTtfrP95Ms", currentTtfrP95);
            cmp.put("previousTtfrP95Ms", previousTtfrP95);
            cmp.put("currentTtfaP95Ms", currentTtfaP95);
            cmp.put("previousTtfaP95Ms", previousTtfaP95);
            comparison = cmp;
        }

        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("from", f.from());
        out.put("to", f.to());
        out.put("asOfMs", asOf);
        out.put("metricVersion", "v2");
        out.put("totalTurns", totals.total());
        out.put("abnormalTurns", totals.abnormal());
        out.put("abnormalRate", totals.total() == 0 ? null
                : (double) totals.abnormal() / (double) totals.total());
        out.put("missingTerminalTurns", totals.missingEnd());
        out.put("failureBreakdown", filled(failureCounts, "arbiter", "execution", "playback", "timeout"));
        out.put("latency", latency);
        out.put("routes", routes);
        out.put("cloudRoutes", cloudRoutes);
        out.put("cache", cache);
        out.put("bargeIn", filled(bargeCounts, "none", "user_barge_in", "system_preempted"));
        out.put("entryTypes", filled(entryCounts, "wake", "button", "followup", "text", "realtime", "unknown"));
        out.put("flavors", filled(flavorCounts, "open", "iflytek", "unknown"));
        out.put("domains", domains);
        out.put("dataQuality", dataQuality);
        out.put("completeness", completeness);
        out.put("availableFilters", availableFilters);
        out.put("comparison", comparison);
        return out;
    }

    // ------------------------------------------------------------------ trends

    static Map<String, Object> buildTrends(Clock clock, Tx tx, Filter f, String gran, long g) throws SQLException {
        Connection c = tx.c;
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("from", f.from());
        out.put("to", f.to());
        out.put("granularity", gran);
        out.put("asOfMs", clock.millis());

        List<Map<String, Object>> buckets = new ArrayList<>();
        if (tx.has(FACTS)) {
            Where w = factsWhere(f);
            Map<Long, BucketCounts> factBuckets = factBucketCounts(c, w, g);
            if (!factBuckets.isEmpty()) {
                // Counts are read from the 5m rollups when they exactly agree with the facts
                // for every bucket. The rollup table is bucket-granular while the request
                // window is not necessarily bucket-aligned; when the two disagree (late/stale
                // rollup, partial boundary bucket, not-yet-created rollup table) fall back to
                // exact fact counts so the bucket sum always equals /overview totalTurns.
                Map<Long, BucketCounts> rollups = tx.has(ROLLUPS) ? rollupBucketCounts(c, f, g) : null;
                boolean useRollups = rollups != null && rollups.equals(factBuckets);
                String bucketExpr = "(start_epoch_ms / " + g + ") * " + g;
                Map<Object, Quantiles> ttfr = groupedQuantiles(c, bucketExpr, "ttfr_ms", w, true);
                Map<Object, Quantiles> ttfa = groupedQuantiles(c, bucketExpr, "ttfa_ms", w, true);

                for (Map.Entry<Long, BucketCounts> e : factBuckets.entrySet()) {
                    long bucket = e.getKey();
                    BucketCounts bc = useRollups ? rollups.get(bucket) : e.getValue();
                    Quantiles tq = ttfr.getOrDefault(bucket, Quantiles.EMPTY);
                    Quantiles aq = ttfa.getOrDefault(bucket, Quantiles.EMPTY);
                    LinkedHashMap<String, Object> b = new LinkedHashMap<>();
                    b.put("bucketStartMs", bucket);
                    b.put("totalTurns", bc.total());
                    b.put("abnormalTurns", bc.abnormal());
                    b.put("abnormalRate", bc.total() == 0 ? null
                            : (double) bc.abnormal() / (double) bc.total());
                    b.put("ttfrCount", tq.count());
                    b.put("ttfrP50Ms", tq.p50());
                    b.put("ttfrP95Ms", tq.p95());
                    b.put("ttfaCount", aq.count());
                    b.put("ttfaP50Ms", aq.p50());
                    b.put("ttfaP95Ms", aq.p95());
                    b.put("failArbiter", bc.failArbiter());
                    b.put("failExecution", bc.failExecution());
                    b.put("failPlayback", bc.failPlayback());
                    b.put("failTimeout", bc.failTimeout());
                    b.put("routeCloudWon", bc.routeCloudWon());
                    b.put("routeLocalPriority", bc.routeLocalPriority());
                    b.put("routeFallback", bc.routeFallback());
                    b.put("missingEnd", bc.missingEnd());
                    b.put("lateEventTurns", bc.lateEventTurns());
                    b.put("badPayloadTurns", bc.badPayloadTurns());
                    buckets.add(b);
                }
            }
        }
        out.put("buckets", buckets);
        return out;
    }

    private static Map<Long, BucketCounts> factBucketCounts(Connection c, Where w, long g) throws SQLException {
        String sql = "SELECT (start_epoch_ms / " + g + ") * " + g + " AS b, count(*), "
                + "COALESCE(SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN primary_failure = 'arbiter' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN primary_failure = 'execution' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN primary_failure = 'playback' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN primary_failure = 'timeout' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN final_route = 'cloud_won' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN final_route = 'local_priority' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN final_route IN ('local_fallback_timeout','local_fallback_offline') "
                + "THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN end_epoch_ms IS NULL THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN has_late_event <> 0 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN has_bad_payload <> 0 THEN 1 ELSE 0 END),0) "
                + "FROM v2_turn_facts" + w.sql() + " GROUP BY 1 ORDER BY 1";
        Map<Long, BucketCounts> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getLong(1), new BucketCounts(rs.getLong(2), rs.getLong(3), rs.getLong(4),
                            rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9),
                            rs.getLong(10), rs.getLong(11), rs.getLong(12), rs.getLong(13)));
                }
            }
        }
        return out;
    }

    /**
     * Rollup counts merged to the requested granularity. The 5m bucket range covers every
     * bucket overlapping [from,to); {@link #buildTrends} verifies equality against the fact
     * counts before using these values.
     */
    private static Map<Long, BucketCounts> rollupBucketCounts(Connection c, Filter f, long g) throws SQLException {
        Where w = new Where();
        w.add("bucket_5m >= ?", floorToBucket(f.from()));
        w.add("bucket_5m < ?", ceilToBucket(f.to()));
        if (f.device() != null) w.add("device_id = ?", f.device());
        if (f.flavor() != null) w.add("app_flavor = ?", f.flavor());
        if (f.version() != null) w.add("app_version = ?", f.version());
        if (f.entry() != null) w.add("entry_type = ?", f.entry());
        if (f.domain() != null) w.add("domain = ?", f.domain());
        String sql = "SELECT (bucket_5m / " + g + ") * " + g + " AS b, "
                + "COALESCE(SUM(total_turns),0), COALESCE(SUM(abnormal_turns),0), "
                + "COALESCE(SUM(fail_arbiter),0), COALESCE(SUM(fail_execution),0), "
                + "COALESCE(SUM(fail_playback),0), COALESCE(SUM(fail_timeout),0), "
                + "COALESCE(SUM(route_cloud_won),0), COALESCE(SUM(route_local_prio),0), "
                + "COALESCE(SUM(route_fallback),0), COALESCE(SUM(missing_end),0), "
                + "COALESCE(SUM(late_event_turns),0), COALESCE(SUM(bad_payload_turns),0) "
                + "FROM v2_metric_rollups_5m" + w.sql() + " GROUP BY 1 HAVING SUM(total_turns) > 0 ORDER BY 1";
        Map<Long, BucketCounts> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getLong(1), new BucketCounts(rs.getLong(2), rs.getLong(3), rs.getLong(4),
                            rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9),
                            rs.getLong(10), rs.getLong(11), rs.getLong(12), rs.getLong(13)));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ aggregate cache
}
