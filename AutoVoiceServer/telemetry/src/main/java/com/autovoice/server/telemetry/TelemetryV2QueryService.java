package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2SqlSupport.SqlWork;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Tx;
import com.autovoice.server.telemetry.TelemetryV2SqlSupport.Where;
import static com.autovoice.server.telemetry.TelemetryV2SqlSupport.*;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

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
    private final TelemetryProperties props;
    private final LiveTailBroker broker;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Semaphore permits = new Semaphore(4, true);
    private final TelemetrySummaryCache summaries = new TelemetrySummaryCache(this::factsVersionToken);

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
        return summaries.get(key, () -> read(tx -> TelemetryV2OverviewQueries.buildOverview(clock, tx, f, comparePrev)));
    }

    public Map<String, Object> overview(long from, long to, String flavor, String version, String entry,
                                        String device, String domain, boolean comparePrev) {
        return overview(new Filter(from, to, flavor, version, entry, device, domain), comparePrev);
    }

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
        return summaries.get(key, () -> read(tx -> TelemetryV2OverviewQueries.buildTrends(clock, tx, f, gran, g)));
    }

    public Map<String, Object> trends(long from, long to, String flavor, String version, String entry,
                                      String device, String domain, String granularity) {
        return trends(new Filter(from, to, flavor, version, entry, device, domain), granularity);
    }

    private static String filterCacheKey(Filter f) {
        return f.from() + "|" + f.to() + "|" + nullToEmpty(f.flavor()) + "|"
                + nullToEmpty(f.version()) + "|" + nullToEmpty(f.entry()) + "|"
                + nullToEmpty(f.device()) + "|" + nullToEmpty(f.domain());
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
        summaries.close();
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
                try (PreparedStatement ps = c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply) + " FROM v2_turn_facts"
                        + page.sql() + " ORDER BY start_epoch_ms DESC, turn_id DESC LIMIT ?")) {
                    bind(ps, page.args);
                    ps.setInt(page.args.size() + 1, query.limit() + 1);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            if (items.size() < query.limit()) items.add(TelemetryV2RowMappers.factMap(rs, rawAuthorized, hasReply));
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
            try (PreparedStatement ps = c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply)
                    + " FROM v2_turn_facts WHERE turn_id = ?")) {
                ps.setString(1, turnId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new NotFound("turn not found");
                    fact = TelemetryV2RowMappers.factMap(rs, rawAuthorized, hasReply);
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
                            while (rs.next()) events.add(TelemetryV2RowMappers.eventMap(mapper, rs, rawAuthorized));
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
                            while (rs.next()) operations.add(TelemetryV2RowMappers.domainOperationMap(rs));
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

    // ------------------------------------------------------------------ navigation

    /** {@code GET /domains/navigation}. Always returns all 13 operations and all 11 outcomes. */
    public Map<String, Object> navigation(Filter filter) {
        if (filter == null) throw new BadRequest("filter is required");
        requireWindow(filter.from(), filter.to());
        return read(tx -> TelemetryV2DomainCompareQueries.buildNavigation(mapper, tx, filter));
    }

    public Map<String, Object> navigation(long from, long to, String flavor, String version, String device) {
        return navigation(new Filter(from, to, flavor, version, null, device, null));
    }

    // ------------------------------------------------------------------ compare

    public Map<String, Object> compare(long from, long to, String leftSpec, String rightSpec) {
        requireWindow(from, to);
        var leftSpecParsed = TelemetryV2DomainCompareQueries.Spec.parse(leftSpec, "leftSpec");
        var rightSpecParsed = TelemetryV2DomainCompareQueries.Spec.parse(rightSpec, "rightSpec");
        return read(tx -> TelemetryV2DomainCompareQueries.buildCompare(
                tx, from, to, leftSpec, rightSpec, leftSpecParsed, rightSpecParsed));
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
            try (PreparedStatement ps = tx.c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply) + " FROM v2_turn_facts"
                    + w.sql() + " ORDER BY start_epoch_ms DESC, turn_id DESC LIMIT ?")) {
                bind(ps, w.args);
                ps.setInt(w.args.size() + 1, LiveTailBroker.SNAPSHOT_LIMIT);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(TelemetryV2RowMappers.factMap(rs, true, hasReply));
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
        summaries.onWrite();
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
                    try (PreparedStatement ps = tx.c.prepareStatement("SELECT " + TelemetryV2RowMappers.factColumns(hasReply)
                            + " FROM v2_turn_facts" + w.sql()
                            + " ORDER BY start_epoch_ms DESC, turn_id DESC")) {
                        bind(ps, w.args);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) out.add(TelemetryV2RowMappers.factMap(rs, true, hasReply));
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

    // ------------------------------------------------------------------ sql execution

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
}
