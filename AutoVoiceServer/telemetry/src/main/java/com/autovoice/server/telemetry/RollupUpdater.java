package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Maintains {@code v2_metric_rollups_5m} as an exact additive projection of
 * {@code v2_turn_facts}: old fact -1, new fact +1. Dimension changes (late events that
 * move a turn to another 5-minute bucket or change flavor/version/entry/domain) are
 * handled naturally because the decrement and increment use each fact's own key.
 *
 * <p>All methods run on the caller's JDBC connection and never commit; the batch pipeline
 * invokes {@link #apply(Connection, TurnFact, TurnFact)} between the fact upsert and its
 * single transaction commit. A zeroed rollup row is removed so Gold only holds buckets
 * backed by at least one fact.</p>
 */
public final class RollupUpdater {

    /** Rollup counter columns in delta-array order. */
    private static final String[] COUNTERS = {
            "total_turns", "abnormal_turns",
            "fail_arbiter", "fail_execution", "fail_playback", "fail_timeout",
            "route_cloud_won", "route_local_prio", "route_fallback",
            "tts_cache_hit", "tts_cache_miss",
            "missing_end", "late_event_turns", "bad_payload_turns",
            "ttfr_sum_ms", "ttfr_valid_count", "ttfa_sum_ms", "ttfa_valid_count"
    };
    private static final String KEY_COLUMNS =
            "bucket_5m, device_id, app_flavor, app_version, entry_type, domain";
    private static final String KEY_WHERE =
            " WHERE bucket_5m = ? AND device_id = ? AND app_flavor = ? AND app_version = ?"
                    + " AND entry_type = ? AND domain = ?";
    private static final String INSERT_SQL;
    private static final String UPDATE_SQL;
    private static final String DELETE_ZERO_SQL;

    static {
        StringBuilder insert = new StringBuilder("INSERT INTO v2_metric_rollups_5m (")
                .append(KEY_COLUMNS);
        for (String counter : COUNTERS) insert.append(", ").append(counter);
        insert.append(") VALUES (?, ?, ?, ?, ?, ?");
        for (int i = 0; i < COUNTERS.length; i++) insert.append(", ?");
        insert.append(") ON CONFLICT(bucket_5m, device_id, app_flavor, app_version, entry_type, domain)")
                .append(" DO UPDATE SET ");
        for (int i = 0; i < COUNTERS.length; i++) {
            if (i > 0) insert.append(", ");
            String counter = COUNTERS[i];
            insert.append(counter).append(" = ").append(counter).append(" + excluded.").append(counter);
        }
        INSERT_SQL = insert.toString();

        StringBuilder update = new StringBuilder("UPDATE v2_metric_rollups_5m SET ");
        for (int i = 0; i < COUNTERS.length; i++) {
            if (i > 0) update.append(", ");
            String counter = COUNTERS[i];
            update.append(counter).append(" = ").append(counter).append(" + ?");
        }
        update.append(KEY_WHERE);
        UPDATE_SQL = update.toString();

        StringBuilder deleteZero = new StringBuilder("DELETE FROM v2_metric_rollups_5m").append(KEY_WHERE);
        for (String counter : COUNTERS) deleteZero.append(" AND ").append(counter).append(" = 0");
        DELETE_ZERO_SQL = deleteZero.toString();
    }

    private RollupUpdater() {
    }

    /**
     * Apply the delta for one fact transition inside the caller's open transaction.
     * {@code before} and {@code after} may be null (new fact / deleted fact).
     */
    public static void apply(Connection connection, TurnFact before, TurnFact after)
            throws SQLException {
        if (before != null) adjust(connection, before, -1);
        if (after != null) adjust(connection, after, +1);
    }

    /**
     * Add ({@code sign == +1}) or subtract ({@code sign == -1}) one fact from its bucket.
     * Subtracting a fact whose bucket row is missing is an invariant violation and throws,
     * causing the pipeline transaction to roll back.
     */
    public static void adjust(Connection connection, TurnFact fact, int sign) throws SQLException {
        if (fact == null) throw new IllegalArgumentException("fact must not be null");
        if (sign != 1 && sign != -1) throw new IllegalArgumentException("sign must be +1 or -1");
        long[] delta = deltaFor(fact, sign);
        String[] key = keyOf(fact);

        if (sign < 0) {
            try (PreparedStatement ps = connection.prepareStatement(UPDATE_SQL)) {
                int i = 1;
                for (long value : delta) ps.setLong(i++, value);
                ps.setLong(i++, fact.bucket5m());
                for (int k = 1; k < key.length; k++) ps.setString(i++, key[k]);
                if (ps.executeUpdate() == 0) {
                    throw new SQLException("rollup row missing while decrementing fact "
                            + fact.turnId() + " (" + String.join("/", key) + ")");
                }
            }
        } else {
            try (PreparedStatement ps = connection.prepareStatement(INSERT_SQL)) {
                int i = 1;
                ps.setLong(i++, fact.bucket5m());
                for (int k = 1; k < key.length; k++) ps.setString(i++, key[k]);
                for (long value : delta) ps.setLong(i++, value);
                ps.executeUpdate();
            }
        }
        try (PreparedStatement ps = connection.prepareStatement(DELETE_ZERO_SQL)) {
            int i = 1;
            ps.setLong(i++, fact.bucket5m());
            for (int k = 1; k < key.length; k++) ps.setString(i++, key[k]);
            ps.executeUpdate();
        }
    }

    /** Recompute the entire Gold table from Silver (used by retention cleanup). */
    public static void rebuildFromFacts(Connection connection) throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.executeUpdate("DELETE FROM v2_metric_rollups_5m");
            st.executeUpdate("""
                    INSERT INTO v2_metric_rollups_5m (
                        bucket_5m, device_id, app_flavor, app_version, entry_type, domain,
                        total_turns, abnormal_turns, fail_arbiter, fail_execution, fail_playback,
                        fail_timeout, route_cloud_won, route_local_prio, route_fallback,
                        tts_cache_hit, tts_cache_miss, missing_end, late_event_turns,
                        bad_payload_turns, ttfr_sum_ms, ttfr_valid_count, ttfa_sum_ms,
                        ttfa_valid_count)
                    SELECT bucket_5m, device_id, app_flavor, app_version, entry_type, domain,
                        COUNT(*),
                        SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN primary_failure = 'arbiter' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN primary_failure = 'execution' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN primary_failure = 'playback' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN primary_failure = 'timeout' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN final_route = 'cloud_won' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN final_route = 'local_priority' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN final_route IN ('local_fallback_timeout','local_fallback_offline')
                                 THEN 1 ELSE 0 END),
                        SUM(CASE WHEN tts_cache_state = 'hit' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN tts_cache_state = 'miss' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN end_epoch_ms IS NULL THEN 1 ELSE 0 END),
                        SUM(CASE WHEN has_late_event <> 0 THEN 1 ELSE 0 END),
                        SUM(CASE WHEN has_bad_payload <> 0 THEN 1 ELSE 0 END),
                        COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfr_ms IS NOT NULL
                                          THEN ttfr_ms ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfr_ms IS NOT NULL
                                          THEN 1 ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfa_ms IS NOT NULL
                                          THEN ttfa_ms ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfa_ms IS NOT NULL
                                          THEN 1 ELSE 0 END), 0)
                    FROM v2_turn_facts
                    GROUP BY bucket_5m, device_id, app_flavor, app_version, entry_type, domain
                    """);
        }
    }

    /** The 18 additive counter deltas for one signed fact contribution. */
    static long[] deltaFor(TurnFact fact, int sign) {
        long[] d = new long[COUNTERS.length];
        d[0] = sign;
        d[1] = sign * (fact.abnormal() ? 1 : 0);
        d[2] = sign * eq(fact.primaryFailure(), "arbiter");
        d[3] = sign * eq(fact.primaryFailure(), "execution");
        d[4] = sign * eq(fact.primaryFailure(), "playback");
        d[5] = sign * eq(fact.primaryFailure(), "timeout");
        d[6] = sign * eq(fact.finalRoute(), "cloud_won");
        d[7] = sign * eq(fact.finalRoute(), "local_priority");
        d[8] = sign * (eq(fact.finalRoute(), "local_fallback_timeout") == 1
                || eq(fact.finalRoute(), "local_fallback_offline") == 1 ? 1 : 0);
        d[9] = sign * eq(fact.ttsCacheState(), "hit");
        d[10] = sign * eq(fact.ttsCacheState(), "miss");
        d[11] = sign * (fact.endEpochMs() == null ? 1 : 0);
        d[12] = sign * (fact.hasLateEvent() ? 1 : 0);
        d[13] = sign * (fact.hasBadPayload() ? 1 : 0);
        boolean ttfrValid = fact.ttfrMs() != null && !"invalid".equals(fact.latencyState());
        d[14] = ttfrValid ? sign * fact.ttfrMs() : 0;
        d[15] = ttfrValid ? sign : 0;
        boolean ttfaValid = fact.ttfaMs() != null && !"invalid".equals(fact.latencyState());
        d[16] = ttfaValid ? sign * fact.ttfaMs() : 0;
        d[17] = ttfaValid ? sign : 0;
        return d;
    }

    private static long eq(String value, String expected) {
        return expected.equals(value) ? 1 : 0;
    }

    private static String[] keyOf(TurnFact fact) {
        return new String[]{Long.toString(fact.bucket5m()), fact.deviceId(), fact.appFlavor(),
                fact.appVersion(), fact.entryType(), fact.domain()};
    }
}
