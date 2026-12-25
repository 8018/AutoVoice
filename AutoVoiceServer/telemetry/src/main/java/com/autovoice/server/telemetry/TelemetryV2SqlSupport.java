package com.autovoice.server.telemetry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Shared SQLite transaction, query builder, and quantile helpers for Telemetry 2.0 queries. */
final class TelemetryV2SqlSupport {
    static final long BUCKET_5M_MS = TelemetryV2QueryService.BUCKET_5M_MS;
    static final String FACTS = "v2_turn_facts";
    static final String RAW = "v2_raw_events";
    static final String OPS = "v2_domain_operations";
    static final String ROLLUPS = "v2_metric_rollups_5m";
    static final String HEALTH = "v2_device_ingest_health";
    static final String META = "v2_store_meta";

    private TelemetryV2SqlSupport() {}

    static final class Tx {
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

    interface SqlWork<T> {
        T run(Tx tx) throws Exception;
    }

    static RuntimeException translateSqlException(SQLException e) {
        int code = e.getErrorCode();
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (code == 5 || code == 6 || code == 9 || message.contains("interrupted") || message.contains("busy")) {
            return new TelemetryV2QueryService.Busy("telemetry read busy or timed out");
        }
        return new IllegalStateException("telemetry v2 read failed", e);
    }

    static Where factsWhere(TelemetryV2QueryService.Filter f) {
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

    static final class Where {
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

    static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object value = args.get(i);
            if (value instanceof Long l) ps.setLong(i + 1, l);
            else if (value instanceof Integer n) ps.setInt(i + 1, n);
            else ps.setString(i + 1, (String) value);
        }
    }

    static long countFacts(Connection c, Where w) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM v2_turn_facts" + w.sql())) {
            bind(ps, w.args);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    static FactTotals factTotals(Connection c, Where w) throws SQLException {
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

    static Map<String, Long> groupCounts(Connection c, String column, Where w) throws SQLException {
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

    static List<String> distinctValues(Connection c, String column, Where w) throws SQLException {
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
    static Quantiles quantiles(Connection c, String column, Where w, boolean excludeInvalidLatency)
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
    static Map<Object, Quantiles> groupedQuantiles(Connection c, String keyExpr, String column,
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

    static LinkedHashMap<String, Object> filled(Map<String, Long> counts, String... keys) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) out.put(key, counts.getOrDefault(key, 0L));
        return out;
    }

    static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    static Long nullableLong(ResultSet rs, int column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    static String placeholders(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    static long floorToBucket(long value) {
        return Math.floorDiv(value, BUCKET_5M_MS) * BUCKET_5M_MS;
    }

    static long ceilToBucket(long value) {
        long remainder = Math.floorMod(value, BUCKET_5M_MS);
        if (remainder == 0) return value;
        long delta = BUCKET_5M_MS - remainder;
        return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
    }

    record Quantiles(long count, Long p50, Long p95, Long p99) {
        static final Quantiles EMPTY = new Quantiles(0, null, null, null);
    }

    record FactTotals(long total, long abnormal, long missingEnd, long badPayload, long lateEvent,
                              long invalidLatency) {
        static final FactTotals EMPTY = new FactTotals(0, 0, 0, 0, 0, 0);
    }

    record BucketCounts(long total, long abnormal, long failArbiter, long failExecution,
                                long failPlayback, long failTimeout, long routeCloudWon,
                                long routeLocalPriority, long routeFallback, long missingEnd,
                                long lateEventTurns, long badPayloadTurns) {}
}
