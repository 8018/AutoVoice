package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetrySchemaV2;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Telemetry 2.0 read/query service. All queries are served from a short-lived, read-only
 * SQLite connection ({@code PRAGMA query_only=ON}, 5s progress-handler deadline, one read
 * transaction per request). At most four connections are in flight; a fifth concurrent caller
 * immediately gets {@link Busy} (HTTP 503) instead of queueing behind the writer.
 *
 * <p>Missing tables are treated as an empty dataset: the response keeps the exact JSON shape
 * from docs/telemetry-v2/04-implementation-contract.md with zero counts and null metrics.
 * This lets the API come up before the v2 write engine has created its schema.</p>
 */
@Service
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"}, havingValue = "true")
public class TelemetryV2QueryService implements TelemetryV2LivePublisher {

    public static final long MAX_WINDOW_MS = 7L * 24L * 60L * 60L * 1000L;
    static final long BUCKET_5M_MS = 300_000L;
    static final long BUCKET_1H_MS = 3_600_000L;
    static final long BUCKET_1D_MS = 86_400_000L;
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    private static final Logger log = LoggerFactory.getLogger(TelemetryV2QueryService.class);
    private static final String FACTS = "v2_turn_facts";
    private static final String RAW = "v2_raw_events";
    private static final String OPS = "v2_domain_operations";
    private static final String ROLLUPS = "v2_metric_rollups_5m";
    private static final String HEALTH = "v2_device_ingest_health";
    private static final String META = "v2_store_meta";
    private static final String REDACTED = "[redacted]";
    private static final Set<String> SUCCESS_LIKE = Set.of("succeeded", "accepted", "handed_off");
    private static final Set<String> L2_PAYLOAD_KEYS =
            Set.of("text", "transcript", "asrText", "llmText", "speakText", "ttsText");
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
    /** Under sustained writes, serve a recent aggregate immediately and refresh it in the background. */
    private static final long ACTIVE_WRITE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(450);
    private static final long ACTIVE_RATE_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int ACTIVE_RATE_MIN_CHANGES = 5;
    private static final long STALE_MIN_FACTS = 5_000L;
    private static final long MAX_STALE_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_SUMMARY_CACHE_ENTRIES = 64;
    private static final int SUMMARY_REFRESH_THREADS = 2;

    private static final String[] LATENCY_KEYS = {
            "ttfr", "ttfa", "localNluMs", "cloudAsrMs", "llmTotalMs", "llmTtftMs",
            "arbiterWaitMs", "ttsSynthMs", "ttsStartupMs"};
    private static final String[] LATENCY_COLUMNS = {
            "ttfr_ms", "ttfa_ms", "local_nlu_ms", "cloud_asr_ms", "llm_total_ms", "llm_ttft_ms",
            "arbiter_wait_ms", "tts_synth_ms", "tts_startup_ms"};

    private static final String FACT_COLUMNS = "turn_id, session_id, device_id, device_model, app_flavor, "
            + "app_version, config_version, entry_type, domain, operation_id, start_epoch_ms, end_epoch_ms, "
            + "bucket_5m, arbiter_state, execution_state, playback_state, primary_failure, final_route, "
            + "cloud_route, tts_cache_state, barge_in_type, ttfr_ms, ttfa_ms, local_nlu_ms, cloud_asr_ms, "
            + "llm_total_ms, llm_ttft_ms, arbiter_wait_ms, tts_synth_ms, tts_startup_ms, latency_state, "
            + "has_late_event, has_bad_payload, has_conflict, clock_skew_ms, asr_cloud, asr_local, "
            + "audio_path, revision, created_ms, updated_ms";
    private static final String FACT_COLUMNS_WITH_REPLY = FACT_COLUMNS + ", reply_text";

    private final TelemetryProperties props;
    private final LiveTailBroker broker;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Semaphore permits = new Semaphore(4, true);
    /**
     * Window/filter → last computed overview/trends response. Every entry is validated
     * against the facts' (row count, max updated_ms, sum revision) token; it can never
     * hide a committed write after the writer has been quiet for 500 ms.
     */
    private final ConcurrentHashMap<String, SummaryCacheEntry> summaryCache = new ConcurrentHashMap<>();
    private final Set<String> refreshingSummaries = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFactChangeNanos = new AtomicLong(0L);
    private final ConcurrentLinkedDeque<Long> factChangeTimesNanos = new ConcurrentLinkedDeque<>();
    private final ExecutorService summaryRefresher = Executors.newFixedThreadPool(SUMMARY_REFRESH_THREADS, runnable -> {
        Thread thread = new Thread(runnable, "telemetry-summary-refresh");
        thread.setDaemon(true);
        return thread;
    });

    // ------------------------------------------------------------------ construction

    /** Standalone constructor (tests / explicit wiring). Creates a private broker. */
    public TelemetryV2QueryService(TelemetryProperties props) {
        this(props, new LiveTailBroker(), new ObjectMapper(), Clock.systemUTC());
    }

    public TelemetryV2QueryService(TelemetryProperties props, LiveTailBroker broker) {
        this(props, broker, new ObjectMapper(), Clock.systemUTC());
    }

    /** Spring wiring: inject the shared broker and Jackson mapper. */
    @Autowired
    public TelemetryV2QueryService(TelemetryProperties props, LiveTailBroker broker, ObjectMapper mapper) {
        this(props, broker, mapper, Clock.systemUTC());
    }

    /** Test overload with a fixed clock. */
    public TelemetryV2QueryService(TelemetryProperties props, LiveTailBroker broker, ObjectMapper mapper,
                                   Clock clock) {
        this.props = props;
        this.broker = broker == null ? new LiveTailBroker() : broker;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public LiveTailBroker liveTailBroker() {
        return broker;
    }

    // ------------------------------------------------------------------ public value types

    /** Thrown for invalid query parameters (HTTP 400). */
    public static class BadRequest extends RuntimeException {
        public BadRequest(String message) {
            super(message);
        }
    }

    /** Thrown when a turn id is not present (HTTP 404). */
    public static class NotFound extends RuntimeException {
        public NotFound(String message) {
            super(message);
        }
    }

    /** Thrown when the four read permits are exhausted or SQLite times out / is busy (HTTP 503). */
    public static class Busy extends RuntimeException {
        public Busy(String message) {
            super(message);
        }
    }

    /** Common filter dimensions. Half-open window [from, to); blank strings mean "not set". */
    public record Filter(long from, long to, String flavor, String version, String entry, String device,
                         String domain) {
        public Filter {
            flavor = blankToNull(flavor);
            version = blankToNull(version);
            entry = blankToNull(entry);
            device = blankToNull(device);
            domain = blankToNull(domain);
        }

        public static Filter of(long from, long to) {
            return new Filter(from, to, null, null, null, null, null);
        }
    }

    /**
     * Parameters of {@code GET /turns}. {@code limit} defaults to 50 and must be 1..200.
     * {@code abnormal=true} restricts to primary_failure &lt;&gt; 'none'; false/null means no
     * restriction. A null/blank optional string means "not set".
     */
    public record TurnsQuery(Filter filter, String q, String failure, String route, Long minTtfr,
                             Long maxTtfr, Long minTtfa, Long maxTtfa, String operation, String cursor,
                             Integer limit, Boolean abnormal) {
        public TurnsQuery {
            if (filter == null) throw new BadRequest("filter is required");
            limit = limit == null ? DEFAULT_LIMIT : limit;
            if (limit < 1 || limit > MAX_LIMIT) {
                throw new BadRequest("limit must be between 1 and " + MAX_LIMIT);
            }
            q = blankToNull(q);
            failure = blankToNull(failure);
            route = blankToNull(route);
            operation = blankToNull(operation);
            cursor = blankToNull(cursor);
            if (abnormal != null && !abnormal) abnormal = null;
        }

        public TurnsQuery(Filter filter, String q, String failure, String route, Long minTtfr, Long maxTtfr,
                          Long minTtfa, Long maxTtfa, String operation, String cursor, Integer limit) {
            this(filter, q, failure, route, minTtfr, maxTtfr, minTtfa, maxTtfa, operation, cursor, limit, null);
        }

        public static TurnsQuery of(Filter filter) {
            return new TurnsQuery(filter, null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    // ------------------------------------------------------------------ validation helpers

    public static void validateWindow(long from, long to) {
        if (from < 0 || to <= from || to - from > MAX_WINDOW_MS) {
            throw new BadRequest("invalid window: require from >= 0, to > from and to - from <= 7 days");
        }
    }

    private static void requireWindow(long from, long to) {
        validateWindow(from, to);
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ------------------------------------------------------------------ overview

    /** {@code GET /overview}. All counts and quantiles are computed from v2_turn_facts. */
    public Map<String, Object> overview(Filter f, boolean comparePrev) {
        if (f == null) throw new BadRequest("filter is required");
        requireWindow(f.from(), f.to());
        String key = "overview|" + filterCacheKey(f) + "|" + comparePrev;
        return cachedSummary(key, () -> read(tx -> buildOverview(tx, f, comparePrev)));
    }

    public Map<String, Object> overview(long from, long to, String flavor, String version, String entry,
                                        String device, String domain, boolean comparePrev) {
        return overview(new Filter(from, to, flavor, version, entry, device, domain), comparePrev);
    }

    private Map<String, Object> buildOverview(Tx tx, Filter f, boolean comparePrev) throws SQLException {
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

    public Map<String, Object> trends(Filter f, String granularity) {
        if (f == null) throw new BadRequest("filter is required");
        requireWindow(f.from(), f.to());
        String gran = granularity == null || granularity.isBlank() ? "5m" : granularity;
        long g = switch (gran) {
            case "5m" -> BUCKET_5M_MS;
            case "1h" -> BUCKET_1H_MS;
            case "1d" -> BUCKET_1D_MS;
            default -> throw new BadRequest("granularity must be one of 5m, 1h, 1d");
        };
        String key = "trends|" + filterCacheKey(f) + "|" + gran;
        return cachedSummary(key, () -> read(tx -> buildTrends(tx, f, gran, g)));
    }

    public Map<String, Object> trends(long from, long to, String flavor, String version, String entry,
                                      String device, String domain, String granularity) {
        return trends(new Filter(from, to, flavor, version, entry, device, domain), granularity);
    }

    private Map<String, Object> buildTrends(Tx tx, Filter f, String gran, long g) throws SQLException {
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

    private record SummaryCacheEntry(String token, Map<String, Object> value, long createdAtNanos,
                                     long factCount) {
    }

    private static String filterCacheKey(Filter f) {
        return f.from() + "|" + f.to() + "|" + nullToEmpty(f.flavor()) + "|"
                + nullToEmpty(f.version()) + "|" + nullToEmpty(f.entry()) + "|"
                + nullToEmpty(f.device()) + "|" + nullToEmpty(f.domain());
    }

    /**
     * Exact aggregate responses are expensive over 100k facts (multiple exact quantiles).
     * They are cached per window/filter and validated by a cheap Silver token. During a
     * sustained ingest stream the previous result is served while one background refresh
     * computes the next snapshot; after 500 ms without a committed turn the next request
     * waits for a synchronous exact recomputation. This bounds visible lag while keeping
     * the G4 overview/trends SLO independent of corpus size.
     */
    private Map<String, Object> cachedSummary(String key, Supplier<Map<String, Object>> compute) {
        String token = factsVersionToken();
        SummaryCacheEntry cached = summaryCache.get(key);
        long now = System.nanoTime();
        if (cached != null && cached.token().equals(token)) {
            return cached.value();
        }
        boolean writesActive = sustainedWritesActive(now);
        // Small windows stay strongly consistent (exact computation is fast). Stale-while-
        // revalidate is reserved for large windows under an actual sustained write stream.
        if (cached != null && cached.factCount() >= STALE_MIN_FACTS && writesActive
                && now - cached.createdAtNanos() < MAX_STALE_NANOS) {
            scheduleSummaryRefresh(key, compute);
            return cached.value();
        }
        Map<String, Object> fresh = compute.get();
        storeSummary(key, token, fresh);
        return fresh;
    }

    private void scheduleSummaryRefresh(String key, Supplier<Map<String, Object>> compute) {
        if (!refreshingSummaries.add(key)) return;
        try {
            summaryRefresher.execute(() -> {
                try {
                    String token = factsVersionToken();
                    Map<String, Object> fresh = compute.get();
                    storeSummary(key, token, fresh);
                } catch (Throwable failure) {
                    log.debug("background telemetry summary refresh skipped: {}", failure.toString());
                } finally {
                    refreshingSummaries.remove(key);
                }
            });
        } catch (RejectedExecutionException rejected) {
            refreshingSummaries.remove(key);
        }
    }

    private void storeSummary(String key, String token, Map<String, Object> value) {
        long facts = 0L;
        Object total = value.get("totalTurns");
        if (total instanceof Number number) {
            facts = number.longValue();
        } else if (value.get("buckets") instanceof List<?> buckets) {
            for (Object item : buckets) {
                if (item instanceof Map<?, ?> bucket && bucket.get("totalTurns") instanceof Number number) {
                    facts += number.longValue();
                }
            }
        }
        summaryCache.put(key, new SummaryCacheEntry(token, value, System.nanoTime(), facts));
        while (summaryCache.size() > MAX_SUMMARY_CACHE_ENTRIES) {
            Map.Entry<String, SummaryCacheEntry> oldest = null;
            for (Map.Entry<String, SummaryCacheEntry> entry : summaryCache.entrySet()) {
                if (entry.getKey().equals(key)) continue;
                if (oldest == null || entry.getValue().createdAtNanos() < oldest.getValue().createdAtNanos()) {
                    oldest = entry;
                }
            }
            if (oldest == null || !summaryCache.remove(oldest.getKey(), oldest.getValue())) break;
        }
    }

    /** True only during a real ingest stream, not after a small functional-test burst. */
    private boolean sustainedWritesActive(long now) {
        if (now - lastFactChangeNanos.get() >= ACTIVE_WRITE_WINDOW_NANOS) return false;
        Long head;
        while ((head = factChangeTimesNanos.peekFirst()) != null
                && now - head > ACTIVE_RATE_WINDOW_NANOS) {
            factChangeTimesNanos.pollFirst();
        }
        return factChangeTimesNanos.size() >= ACTIVE_RATE_MIN_CHANGES;
    }

    /** Cheap change detector; SUM(revision) catches in-place updates with an equal timestamp. */
    private String factsVersionToken() {
        return read(tx -> {
            if (!tx.has(FACTS)) return "0:0:0";
            // The writer bumps this row in the same SQLite transaction as facts/rollups.
            // Databases seeded directly in tests have no meta row; fall back to the slower
            // aggregate token so those changes are still observed.
            if (tx.has(META)) {
                try (PreparedStatement ps = tx.c.prepareStatement(
                        "SELECT value FROM v2_store_meta WHERE key = 'facts_version'")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) return "meta:" + rs.getString(1);
                    }
                }
            }
            try (PreparedStatement ps = tx.c.prepareStatement(
                    "SELECT count(*), COALESCE(MAX(updated_ms),0), COALESCE(SUM(revision),0) "
                            + "FROM v2_turn_facts");
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return "0:0:0";
                return rs.getLong(1) + ":" + rs.getLong(2) + ":" + rs.getLong(3);
            }
        });
    }

    @PreDestroy
    public void closeSummaryRefresher() {
        summaryRefresher.shutdownNow();
    }

    // ------------------------------------------------------------------ turns

    /** {@code GET /turns}. {@code rawAuthorized} is true only for admin + transcript capture. */
    public Map<String, Object> turns(TurnsQuery query, boolean rawAuthorized) {
        if (query == null) throw new BadRequest("query is required");
        requireWindow(query.filter().from(), query.filter().to());
        // Cursor validation must fail with 400 even when the schema has not been created yet.
        Cursor cursor = query.cursor() == null ? null : Cursor.decode(query.cursor());
        return read(tx -> {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            if (!tx.has(FACTS)) {
                out.put("items", List.of());
                out.put("total", 0L);
                out.put("nextCursor", null);
                return out;
            }
            Connection c = tx.c;
            boolean hasReply = tx.hasColumn(FACTS, "reply_text");
            Where base = turnsWhere(query, rawAuthorized, hasReply, null);
            long total = countFacts(c, base);
            List<Map<String, Object>> items = new ArrayList<>();
            boolean more = false;
            if (total > 0) {
                Where page = turnsWhere(query, rawAuthorized, hasReply, cursor);
                try (PreparedStatement ps = c.prepareStatement("SELECT " + factColumns(hasReply) + " FROM v2_turn_facts"
                        + page.sql() + " ORDER BY start_epoch_ms DESC, turn_id DESC LIMIT ?")) {
                    bind(ps, page.args);
                    ps.setInt(page.args.size() + 1, query.limit() + 1);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (items.size() < query.limit()) items.add(factMap(rs, rawAuthorized, hasReply));
                            else {
                                more = true;
                                break;
                            }
                        }
                    }
                }
            }
            String nextCursor = null;
            if (more && !items.isEmpty()) {
                Map<String, Object> last = items.get(items.size() - 1);
                nextCursor = Cursor.encode((Long) last.get("startEpochMs"), (String) last.get("turnId"));
            }
            out.put("items", items);
            out.put("total", total);
            out.put("nextCursor", nextCursor);
            return out;
        });
    }

    private Where turnsWhere(TurnsQuery q, boolean rawAuthorized, boolean hasReply, Cursor cursor) {
        Where w = factsWhere(q.filter());
        if (q.q() != null) {
            String pattern = "%" + escapeLike(q.q()) + "%";
            StringBuilder clause = new StringBuilder("(turn_id LIKE ? ESCAPE '\\' OR device_id LIKE ? ESCAPE '\\' "
                    + "OR operation_id LIKE ? ESCAPE '\\'");
            List<Object> args = new ArrayList<>();
            args.add(pattern);
            args.add(pattern);
            args.add(pattern);
            if (rawAuthorized) {
                clause.append(" OR asr_cloud LIKE ? ESCAPE '\\' OR asr_local LIKE ? ESCAPE '\\'");
                args.add(pattern);
                args.add(pattern);
                if (hasReply) {
                    clause.append(" OR reply_text LIKE ? ESCAPE '\\'");
                    args.add(pattern);
                }
            }
            clause.append(")");
            w.add(clause.toString(), args.toArray());
        }
        if (q.failure() != null) w.add("primary_failure = ?", q.failure());
        if (q.route() != null) w.add("final_route = ?", q.route());
        if (Boolean.TRUE.equals(q.abnormal())) w.add("primary_failure <> 'none'");
        if (q.minTtfr() != null) w.add("(ttfr_ms IS NOT NULL AND ttfr_ms >= ?)", q.minTtfr());
        if (q.maxTtfr() != null) w.add("(ttfr_ms IS NOT NULL AND ttfr_ms <= ?)", q.maxTtfr());
        if (q.minTtfa() != null) w.add("(ttfa_ms IS NOT NULL AND ttfa_ms >= ?)", q.minTtfa());
        if (q.maxTtfa() != null) w.add("(ttfa_ms IS NOT NULL AND ttfa_ms <= ?)", q.maxTtfa());
        if (q.operation() != null) w.add("operation_id = ?", q.operation());
        if (cursor != null) {
            w.add("(start_epoch_ms < ? OR (start_epoch_ms = ? AND turn_id < ?))",
                    cursor.startEpochMs(), cursor.startEpochMs(), cursor.turnId());
        }
        return w;
    }

    private static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private record Cursor(long startEpochMs, String turnId) {
        static String encode(long startEpochMs, String turnId) {
            String raw = startEpochMs + "|" + turnId;
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String encoded) {
            try {
                String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
                int bar = raw.indexOf('|');
                if (bar <= 0 || bar == raw.length() - 1) throw new BadRequest("invalid cursor");
                long start = Long.parseLong(raw.substring(0, bar));
                String turnId = raw.substring(bar + 1);
                if (turnId.isEmpty()) throw new BadRequest("invalid cursor");
                return new Cursor(start, turnId);
            } catch (IllegalArgumentException e) {
                throw new BadRequest("invalid cursor");
            }
        }
    }

    // ------------------------------------------------------------------ detail

    public Map<String, Object> detail(String turnId) {
        return detail(turnId, true, false);
    }

    /**
     * {@code GET /turns/{turnId}}. Viewer reads get "[redacted]" for non-blank transcripts and
     * L2 payload fields; only an admin request with transcript capture enabled passes
     * {@code rawAuthorized=true}. Missing facts raise {@link NotFound} (404).
     */
    public Map<String, Object> detail(String turnId, boolean includeRaw, boolean rawAuthorized) {
        if (turnId == null || turnId.isBlank()) throw new NotFound("turn not found");
        return read(tx -> {
            if (!tx.has(FACTS)) throw new NotFound("turn not found");
            Connection c = tx.c;
            boolean hasReply = tx.hasColumn(FACTS, "reply_text");
            Map<String, Object> fact;
            try (PreparedStatement ps = c.prepareStatement("SELECT " + factColumns(hasReply)
                    + " FROM v2_turn_facts WHERE turn_id = ?")) {
                ps.setString(1, turnId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new NotFound("turn not found");
                    fact = factMap(rs, rawAuthorized, hasReply);
                }
            }
            List<Map<String, Object>> events = List.of();
            List<Map<String, Object>> operations = List.of();
            if (includeRaw) {
                events = new ArrayList<>();
                if (tx.has(RAW)) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT id, event_uid, turn_id, session_id, "
                            + "device_id, span_id, parent_span_id, emitter, stage, phase, event_epoch_ms, "
                            + "device_mono_ms, duration_ms, level, result, reason, domain, operation_id, "
                            + "payload_json, received_ms FROM v2_raw_events WHERE turn_id = ? "
                            + "ORDER BY (device_mono_ms IS NULL), device_mono_ms, event_epoch_ms, id")) {
                        ps.setString(1, turnId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) events.add(eventMap(rs, rawAuthorized));
                        }
                    }
                }
                operations = new ArrayList<>();
                if (tx.has(OPS)) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT operation_uid, turn_id, device_id, "
                            + "app_flavor, app_version, domain, operation_name, outcome, duration_ms, "
                            + "finished_epoch_ms, created_ms FROM v2_domain_operations WHERE turn_id = ? "
                            + "ORDER BY finished_epoch_ms, operation_uid")) {
                        ps.setString(1, turnId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) operations.add(domainOperationMap(rs));
                        }
                    }
                }
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("fact", fact);
            out.put("events", events);
            out.put("domainOperations", operations);
            return out;
        });
    }

    private static String factColumns(boolean hasReply) {
        return hasReply ? FACT_COLUMNS_WITH_REPLY : FACT_COLUMNS;
    }

    private Map<String, Object> factMap(ResultSet rs, boolean rawAuthorized, boolean hasReply) throws SQLException {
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

    private Map<String, Object> eventMap(ResultSet rs, boolean rawAuthorized) throws SQLException {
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
        m.put("payload", payload(rs.getString("payload_json"), rawAuthorized));
        m.put("receivedMs", rs.getLong("received_ms"));
        return m;
    }

    private static Map<String, Object> domainOperationMap(ResultSet rs) throws SQLException {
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
    private Map<String, Object> payload(String json, boolean rawAuthorized) {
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

    private static String transcript(String value, boolean rawAuthorized) {
        if (value == null) return null;
        if (value.isBlank()) return value;
        return rawAuthorized ? value : REDACTED;
    }

    // ------------------------------------------------------------------ navigation

    /** {@code GET /domains/navigation}. Always returns all 13 operations and all 11 outcomes. */
    public Map<String, Object> navigation(Filter filter) {
        if (filter == null) throw new BadRequest("filter is required");
        requireWindow(filter.from(), filter.to());
        Filter f = new Filter(filter.from(), filter.to(), filter.flavor(), filter.version(), null,
                filter.device(), "navigation");
        return read(tx -> buildNavigation(tx, f));
    }

    public Map<String, Object> navigation(long from, long to, String flavor, String version, String device) {
        return navigation(new Filter(from, to, flavor, version, null, device, "navigation"));
    }

    private Map<String, Object> buildNavigation(Tx tx, Filter f) throws SQLException {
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
        out.put("handshakes", handshakes(c, tx, f));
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

    private Map<String, Object> handshakes(Connection c, Tx tx, Filter f) throws SQLException {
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
                        Map<String, Object> payload = payload(rs.getString("payload_json"), true);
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

    // ------------------------------------------------------------------ compare

    /**
     * {@code GET /compare}. Slices are single-dimension predicates such as
     * {@code flavor:open} or {@code version=1.4.1}; flavor/entry/domain values must be part
     * of the schema enums, while version/device accept any non-blank value.
     */
    public Map<String, Object> compare(long from, long to, String leftSpec, String rightSpec) {
        requireWindow(from, to);
        Spec leftSpecParsed = Spec.parse(leftSpec, "leftSpec");
        Spec rightSpecParsed = Spec.parse(rightSpec, "rightSpec");
        return read(tx -> {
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
        });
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

    private SliceResult slice(Tx tx, long from, long to, Spec spec) throws SQLException {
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

    private record Spec(String field, String value, String column) {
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

    // ------------------------------------------------------------------ live tail

    /**
     * Recent turn summaries for a new Live Tail subscriber (newest first, at most 20),
     * filtered only by device and app flavor. Transcript fields are left intact here; the
     * broker redacts them per subscriber unless that subscriber was authorized for raw text.
     */
    public List<Map<String, Object>> recentLiveTurns(String device, String flavor) {
        String d = blankToNull(device);
        String fl = blankToNull(flavor);
        return read(tx -> {
            if (!tx.has(FACTS)) return List.of();
            boolean hasReply = tx.hasColumn(FACTS, "reply_text");
            Where w = new Where();
            if (d != null) w.add("device_id = ?", d);
            if (fl != null) w.add("app_flavor = ?", fl);
            List<Map<String, Object>> out = new ArrayList<>();
            try (PreparedStatement ps = tx.c.prepareStatement("SELECT " + factColumns(hasReply) + " FROM v2_turn_facts"
                    + w.sql() + " ORDER BY start_epoch_ms DESC, turn_id DESC LIMIT ?")) {
                bind(ps, w.args);
                ps.setInt(w.args.size() + 1, LiveTailBroker.SNAPSHOT_LIMIT);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(factMap(rs, true, hasReply));
                }
            }
            return out;
        });
    }

    /**
     * Loads the updated turn facts after an ingest commit and fans them out through the
     * broker. Live Tail is best-effort: a busy/timed-out read or a missing table never throws
     * back into the ingest thread.
     */
    @Override
    public void publishTurnIds(List<String> turnIds) {
        if (turnIds == null || turnIds.isEmpty()) return;
        long changedAt = System.nanoTime();
        lastFactChangeNanos.set(changedAt);
        factChangeTimesNanos.addLast(changedAt);
        while (factChangeTimesNanos.size() > 128) factChangeTimesNanos.pollFirst();
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(turnIds));
        ids.removeIf(id -> id == null || id.isBlank());
        if (ids.isEmpty()) return;
        List<Map<String, Object>> turns = new ArrayList<>();
        try {
            for (int start = 0; start < ids.size(); start += 400) {
                List<String> chunk = ids.subList(start, Math.min(ids.size(), start + 400));
                List<Map<String, Object>> page = read(tx -> {
                    if (!tx.has(FACTS)) return List.of();
                    boolean hasReply = tx.hasColumn(FACTS, "reply_text");
                    Where w = new Where();
                    w.add("turn_id IN (" + placeholders(chunk.size()) + ")", chunk.toArray(new Object[0]));
                    List<Map<String, Object>> out = new ArrayList<>();
                    try (PreparedStatement ps = tx.c.prepareStatement("SELECT " + factColumns(hasReply)
                            + " FROM v2_turn_facts" + w.sql()
                            + " ORDER BY start_epoch_ms DESC, turn_id DESC")) {
                        bind(ps, w.args);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) out.add(factMap(rs, true, hasReply));
                        }
                    }
                    return out;
                });
                turns.addAll(page);
            }
        } catch (Busy busy) {
            log.debug("live tail publish skipped: telemetry read pool busy");
            return;
        } catch (RuntimeException e) {
            log.warn("live tail publish failed: {}", e.toString());
            return;
        }
        if (!turns.isEmpty()) broker.publish(turns);
    }

    // ------------------------------------------------------------------ sql helpers

    private static final class Tx {
        final Connection c;
        private final Map<String, Boolean> tableCache = new LinkedHashMap<>();
        private final Map<String, Set<String>> columnCache = new LinkedHashMap<>();

        Tx(Connection c) {
            this.c = c;
        }

        boolean has(String table) throws SQLException {
            if (c == null) return false;
            Boolean cached = tableCache.get(table);
            if (cached == null) {
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ? LIMIT 1")) {
                    ps.setString(1, table);
                    try (ResultSet rs = ps.executeQuery()) {
                        cached = rs.next();
                    }
                }
                tableCache.put(table, cached);
            }
            return cached;
        }

        boolean hasColumn(String table, String column) throws SQLException {
            if (!has(table)) return false;
            Set<String> cols = columnCache.get(table);
            if (cols == null) {
                cols = new HashSet<>();
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
                    while (rs.next()) cols.add(rs.getString("name").toLowerCase(java.util.Locale.ROOT));
                }
                columnCache.put(table, cols);
            }
            return cols.contains(column.toLowerCase(java.util.Locale.ROOT));
        }
    }

    private interface SqlWork<T> {
        T run(Tx tx) throws Exception;
    }

    private <T> T read(SqlWork<T> work) {
        // Four read connections are the hard concurrency bound. Wait briefly for a permit
        // instead of turning a millisecond-scale overlap with the visibility poller into 503;
        // a genuinely saturated reader pool still fails fast with Retry-After.
        boolean acquired;
        try {
            acquired = permits.tryAcquire(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Busy("telemetry query interrupted while waiting for a reader");
        }
        if (!acquired) {
            throw new Busy("too many concurrent telemetry queries");
        }
        try {
            Path path = Path.of(props.dbPath());
            // Do not open (and thereby create) a database file before the write engine has
            // initialized it: a missing file is simply an empty dataset.
            if (!Files.isRegularFile(path)) {
                return work.run(new Tx(null));
            }
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path)) {
                try (Statement st = c.createStatement()) {
                    st.execute("PRAGMA query_only=ON");
                    st.execute("PRAGMA busy_timeout=2000");
                }
                final long deadline = System.nanoTime() + 5_000_000_000L;
                org.sqlite.ProgressHandler.setHandler(c, 10_000, new org.sqlite.ProgressHandler() {
                    @Override
                    protected int progress() {
                        return System.nanoTime() > deadline ? 1 : 0;
                    }
                });
                c.setAutoCommit(false);
                try {
                    T result = work.run(new Tx(c));
                    c.commit();
                    return result;
                } catch (Exception e) {
                    try {
                        c.rollback();
                    } catch (SQLException ignored) {
                        // no transaction to roll back
                    }
                    throw e;
                }
            }
        } catch (SQLException e) {
            throw translateSqlException(e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("telemetry v2 read failed", e);
        } finally {
            permits.release();
        }
    }

    private static RuntimeException translateSqlException(SQLException e) {
        int code = e.getErrorCode();
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (code == 5 || code == 6 || code == 9 || message.contains("interrupted") || message.contains("busy")) {
            return new Busy("telemetry read busy or timed out");
        }
        return new IllegalStateException("telemetry v2 read failed", e);
    }

    private static Where factsWhere(Filter f) {
        Where w = new Where();
        w.add("start_epoch_ms >= ?", f.from());
        w.add("start_epoch_ms < ?", f.to());
        if (f.flavor() != null) w.add("app_flavor = ?", f.flavor());
        if (f.version() != null) w.add("app_version = ?", f.version());
        if (f.entry() != null) w.add("entry_type = ?", f.entry());
        if (f.device() != null) w.add("device_id = ?", f.device());
        if (f.domain() != null) w.add("domain = ?", f.domain());
        return w;
    }

    private static final class Where {
        private final StringBuilder sql = new StringBuilder(" WHERE 1=1");
        final List<Object> args = new ArrayList<>();

        Where add(String clause, Object... values) {
            sql.append(" AND ").append(clause);
            for (Object value : values) args.add(value);
            return this;
        }

        String sql() {
            return sql.toString();
        }
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object value = args.get(i);
            if (value instanceof Long l) ps.setLong(i + 1, l);
            else if (value instanceof Integer n) ps.setInt(i + 1, n);
            else ps.setString(i + 1, (String) value);
        }
    }

    private static long countFacts(Connection c, Where w) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM v2_turn_facts" + w.sql())) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static FactTotals factTotals(Connection c, Where w) throws SQLException {
        String sql = "SELECT count(*), "
                + "COALESCE(SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN end_epoch_ms IS NULL THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN has_bad_payload <> 0 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN has_late_event <> 0 THEN 1 ELSE 0 END),0), "
                + "COALESCE(SUM(CASE WHEN latency_state = 'invalid' THEN 1 ELSE 0 END),0) "
                + "FROM v2_turn_facts" + w.sql();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return FactTotals.EMPTY;
                return new FactTotals(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getLong(5), rs.getLong(6));
            }
        }
    }

    private static Map<String, Long> groupCounts(Connection c, String column, Where w) throws SQLException {
        LinkedHashMap<String, Long> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT " + column + ", count(*) FROM v2_turn_facts"
                + w.sql() + " GROUP BY " + column + " ORDER BY " + column)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(nullToEmpty(rs.getString(1)), rs.getLong(2));
            }
        }
        return out;
    }

    private static List<String> distinctValues(Connection c, String column, Where w) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT " + column + " FROM v2_turn_facts"
                + w.sql() + " AND " + column + " IS NOT NULL AND trim(" + column + ") <> '' ORDER BY "
                + column)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        }
        return out;
    }

    /**
     * Exact nearest-rank quantiles over one facts column. Only rows whose latency_state is
     * not "invalid" (for latency metrics) and whose column is non-null participate. The rank
     * is ceil(p*n)-1, expressed in integer arithmetic so no floating point rounding can shift
     * a sample. SQLite 3.45 bundled with sqlite-jdbc has no percentile aggregate, so a window
     * function over the filtered rows is used.
     */
    private static Quantiles quantiles(Connection c, String column, Where w, boolean excludeInvalidLatency)
            throws SQLException {
        String sql = "WITH v AS (SELECT " + column + " AS x FROM v2_turn_facts" + w.sql()
                + (excludeInvalidLatency ? " AND latency_state <> 'invalid'" : "")
                + " AND " + column + " IS NOT NULL), "
                + "r AS (SELECT x, row_number() OVER (ORDER BY x) AS rn, count(*) OVER () AS n FROM v) "
                + "SELECT n, MAX(CASE WHEN rn = (50 * n + 99) / 100 THEN x END) AS p50, "
                + "MAX(CASE WHEN rn = (95 * n + 99) / 100 THEN x END) AS p95, "
                + "MAX(CASE WHEN rn = (99 * n + 99) / 100 THEN x END) AS p99 "
                + "FROM r GROUP BY n";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Quantiles.EMPTY;
                return new Quantiles(rs.getLong(1), nullableLong(rs, 2), nullableLong(rs, 3),
                        nullableLong(rs, 4));
            }
        }
    }

    /** Same quantile rule grouped by a numeric bucket expression (trends) or a text domain. */
    private static Map<Object, Quantiles> groupedQuantiles(Connection c, String keyExpr, String column,
                                                            Where w, boolean excludeInvalidLatency)
            throws SQLException {
        String sql = "WITH v AS (SELECT " + keyExpr + " AS k, " + column + " AS x FROM v2_turn_facts" + w.sql()
                + (excludeInvalidLatency ? " AND latency_state <> 'invalid'" : "")
                + " AND " + column + " IS NOT NULL), "
                + "r AS (SELECT k, x, row_number() OVER (PARTITION BY k ORDER BY x) AS rn, "
                + "count(*) OVER (PARTITION BY k) AS n FROM v) "
                + "SELECT k, n, MAX(CASE WHEN rn = (50 * n + 99) / 100 THEN x END) AS p50, "
                + "MAX(CASE WHEN rn = (95 * n + 99) / 100 THEN x END) AS p95, "
                + "MAX(CASE WHEN rn = (99 * n + 99) / 100 THEN x END) AS p99 "
                + "FROM r GROUP BY k, n";
        Map<Object, Quantiles> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Object key = rs.getObject(1);
                    if (key instanceof Number number) key = number.longValue();
                    out.put(key, new Quantiles(rs.getLong(2), nullableLong(rs, 3), nullableLong(rs, 4),
                            nullableLong(rs, 5)));
                }
            }
        }
        return out;
    }

    private static LinkedHashMap<String, Object> filled(Map<String, Long> counts, String... keys) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) out.put(key, counts.getOrDefault(key, 0L));
        return out;
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rs, int column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    private static long floorToBucket(long value) {
        return Math.floorDiv(value, BUCKET_5M_MS) * BUCKET_5M_MS;
    }

    private static long ceilToBucket(long value) {
        long remainder = Math.floorMod(value, BUCKET_5M_MS);
        if (remainder == 0) return value;
        long delta = BUCKET_5M_MS - remainder;
        return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
    }

    private record Quantiles(long count, Long p50, Long p95, Long p99) {
        static final Quantiles EMPTY = new Quantiles(0, null, null, null);
    }

    private record FactTotals(long total, long abnormal, long missingEnd, long badPayload, long lateEvent,
                              long invalidLatency) {
        static final FactTotals EMPTY = new FactTotals(0, 0, 0, 0, 0, 0);
    }

    private record BucketCounts(long total, long abnormal, long failArbiter, long failExecution,
                                long failPlayback, long failTimeout, long routeCloudWon,
                                long routeLocalPriority, long routeFallback, long missingEnd,
                                long lateEventTurns, long badPayloadTurns) {}
}
