package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2Models.DomainOperation;
import com.autovoice.server.telemetry.TelemetryV2Models.IngestHealthRow;
import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.autovoice.server.telemetry.TelemetryV2Models.SessionRow;
import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SQLite implementation of the Telemetry 2.0 write store. One persistent writer connection
 * is opened in the constructor (WAL, synchronous=NORMAL, busy_timeout=5000,
 * temp_store=MEMORY) and the v2 DDL from the implementation contract is created idempotently.
 * Read-only query code opens its own connection to the same database file.
 *
 * <p>This class holds no lock: callers must serialize access to one thread, as
 * {@link BatchIngestPipeline}'s writer thread does. Transaction boundaries are controlled
 * by the caller through {@link #connection()} / {@link #begin()} / {@link #commit()} /
 * {@link #rollback()}.</p>
 */
public class SqliteTelemetryV2Store implements TelemetryRepository {

    private static final Logger LOG = LoggerFactory.getLogger(SqliteTelemetryV2Store.class);

    /** Raw-event columns written by insertRawEvent, in bind order (id is autoincrement). */
    private static final String[] RAW_COLUMNS = {
            "event_uid", "turn_id", "session_id", "device_id", "device_model", "app_flavor",
            "app_version", "config_version", "span_id", "parent_span_id", "emitter", "stage",
            "phase", "event_epoch_ms", "device_mono_ms", "duration_ms", "level", "result",
            "reason", "domain", "operation_id", "payload_json", "received_ms"
    };
    private static final String INSERT_RAW_SQL;

    /** v2_turn_facts columns in contract order (42, including reply_text). */
    private static final String[] FACT_COLUMNS = {
            "turn_id", "session_id", "device_id", "device_model", "app_flavor", "app_version",
            "config_version", "entry_type", "domain", "operation_id", "start_epoch_ms",
            "end_epoch_ms", "bucket_5m", "arbiter_state", "execution_state", "playback_state",
            "primary_failure", "final_route", "cloud_route", "tts_cache_state", "barge_in_type",
            "ttfr_ms", "ttfa_ms", "local_nlu_ms", "cloud_asr_ms", "llm_total_ms", "llm_ttft_ms",
            "arbiter_wait_ms", "tts_synth_ms", "tts_startup_ms", "latency_state",
            "has_late_event", "has_bad_payload", "has_conflict", "clock_skew_ms", "asr_cloud",
            "asr_local", "reply_text", "audio_path", "revision", "created_ms", "updated_ms"
    };
    private static final String SAVE_FACT_SQL;

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS v2_sessions (
                session_id         TEXT PRIMARY KEY,
                device_id          TEXT NOT NULL DEFAULT '',
                device_model       TEXT NOT NULL DEFAULT '',
                app_flavor         TEXT NOT NULL DEFAULT 'unknown',
                app_version        TEXT NOT NULL DEFAULT '',
                config_version     TEXT NOT NULL DEFAULT '',
                network_type       TEXT NOT NULL DEFAULT 'unknown',
                connected_ms       INTEGER,
                last_active_ms     INTEGER NOT NULL,
                reconnect_count    INTEGER NOT NULL DEFAULT 0,
                clock_offset_ms    INTEGER,
                rtt_ms             INTEGER
            );
            CREATE TABLE IF NOT EXISTS v2_raw_events (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                event_uid          TEXT NOT NULL UNIQUE,
                turn_id            TEXT,
                session_id         TEXT NOT NULL DEFAULT '',
                device_id          TEXT NOT NULL DEFAULT '',
                device_model       TEXT NOT NULL DEFAULT '',
                app_flavor         TEXT NOT NULL DEFAULT 'unknown',
                app_version        TEXT NOT NULL DEFAULT '',
                config_version     TEXT NOT NULL DEFAULT '',
                span_id            TEXT,
                parent_span_id     TEXT,
                emitter            TEXT NOT NULL,
                stage              TEXT NOT NULL,
                phase              TEXT NOT NULL DEFAULT 'point',
                event_epoch_ms     INTEGER NOT NULL,
                device_mono_ms     INTEGER,
                duration_ms        INTEGER,
                level              TEXT NOT NULL DEFAULT 'info',
                result             TEXT,
                reason             TEXT,
                domain             TEXT,
                operation_id       TEXT,
                payload_json       TEXT,
                received_ms        INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_v2_events_turn ON v2_raw_events(turn_id, id);
            CREATE INDEX IF NOT EXISTS idx_v2_events_received ON v2_raw_events(received_ms);
            CREATE INDEX IF NOT EXISTS idx_v2_events_stage_ts ON v2_raw_events(stage, event_epoch_ms);
            CREATE TABLE IF NOT EXISTS v2_turn_facts (
                turn_id            TEXT PRIMARY KEY,
                session_id         TEXT NOT NULL DEFAULT '',
                device_id          TEXT NOT NULL DEFAULT '',
                device_model       TEXT NOT NULL DEFAULT '',
                app_flavor         TEXT NOT NULL DEFAULT 'unknown',
                app_version        TEXT NOT NULL DEFAULT '',
                config_version     TEXT NOT NULL DEFAULT '',
                entry_type         TEXT NOT NULL DEFAULT 'unknown',
                domain             TEXT NOT NULL DEFAULT 'unknown',
                operation_id       TEXT NOT NULL DEFAULT '',
                start_epoch_ms     INTEGER NOT NULL,
                end_epoch_ms       INTEGER,
                bucket_5m          INTEGER NOT NULL,
                arbiter_state      TEXT NOT NULL DEFAULT 'absent',
                execution_state    TEXT NOT NULL DEFAULT 'absent',
                playback_state     TEXT NOT NULL DEFAULT 'absent',
                primary_failure    TEXT NOT NULL DEFAULT 'none',
                final_route        TEXT NOT NULL DEFAULT 'absent',
                cloud_route        TEXT NOT NULL DEFAULT 'absent',
                tts_cache_state    TEXT NOT NULL DEFAULT 'absent',
                barge_in_type      TEXT NOT NULL DEFAULT 'none',
                ttfr_ms            INTEGER,
                ttfa_ms            INTEGER,
                local_nlu_ms       INTEGER,
                cloud_asr_ms       INTEGER,
                llm_total_ms       INTEGER,
                llm_ttft_ms        INTEGER,
                arbiter_wait_ms    INTEGER,
                tts_synth_ms       INTEGER,
                tts_startup_ms     INTEGER,
                latency_state      TEXT NOT NULL DEFAULT 'missing',
                has_late_event     INTEGER NOT NULL DEFAULT 0,
                has_bad_payload    INTEGER NOT NULL DEFAULT 0,
                has_conflict       INTEGER NOT NULL DEFAULT 0,
                clock_skew_ms      INTEGER,
                asr_cloud          TEXT,
                asr_local          TEXT,
                reply_text         TEXT,
                audio_path         TEXT,
                revision           INTEGER NOT NULL DEFAULT 1,
                created_ms         INTEGER NOT NULL,
                updated_ms         INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_v2_turns_window ON v2_turn_facts(start_epoch_ms DESC, turn_id DESC);
            CREATE INDEX IF NOT EXISTS idx_v2_turns_dim ON v2_turn_facts(start_epoch_ms, app_flavor, app_version, entry_type, device_id);
            CREATE INDEX IF NOT EXISTS idx_v2_turns_fail ON v2_turn_facts(primary_failure, start_epoch_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_v2_turns_domain ON v2_turn_facts(domain, start_epoch_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_v2_turns_created ON v2_turn_facts(created_ms);
            CREATE TABLE IF NOT EXISTS v2_domain_operations (
                operation_uid      TEXT PRIMARY KEY,
                turn_id            TEXT,
                device_id          TEXT NOT NULL DEFAULT '',
                app_flavor         TEXT NOT NULL DEFAULT 'unknown',
                app_version        TEXT NOT NULL DEFAULT '',
                domain             TEXT NOT NULL,
                operation_name     TEXT NOT NULL,
                outcome            TEXT NOT NULL,
                duration_ms        INTEGER,
                finished_epoch_ms  INTEGER NOT NULL,
                created_ms         INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_v2_ops_query ON v2_domain_operations(domain, finished_epoch_ms, device_id);
            CREATE INDEX IF NOT EXISTS idx_v2_ops_turn ON v2_domain_operations(turn_id);
            CREATE TABLE IF NOT EXISTS v2_metric_rollups_5m (
                bucket_5m          INTEGER NOT NULL,
                device_id          TEXT NOT NULL,
                app_flavor         TEXT NOT NULL,
                app_version        TEXT NOT NULL,
                entry_type         TEXT NOT NULL,
                domain             TEXT NOT NULL,
                total_turns        INTEGER NOT NULL DEFAULT 0,
                abnormal_turns     INTEGER NOT NULL DEFAULT 0,
                fail_arbiter       INTEGER NOT NULL DEFAULT 0,
                fail_execution     INTEGER NOT NULL DEFAULT 0,
                fail_playback      INTEGER NOT NULL DEFAULT 0,
                fail_timeout       INTEGER NOT NULL DEFAULT 0,
                route_cloud_won    INTEGER NOT NULL DEFAULT 0,
                route_local_prio   INTEGER NOT NULL DEFAULT 0,
                route_fallback     INTEGER NOT NULL DEFAULT 0,
                tts_cache_hit      INTEGER NOT NULL DEFAULT 0,
                tts_cache_miss     INTEGER NOT NULL DEFAULT 0,
                missing_end        INTEGER NOT NULL DEFAULT 0,
                late_event_turns   INTEGER NOT NULL DEFAULT 0,
                bad_payload_turns  INTEGER NOT NULL DEFAULT 0,
                ttfr_sum_ms        INTEGER NOT NULL DEFAULT 0,
                ttfr_valid_count   INTEGER NOT NULL DEFAULT 0,
                ttfa_sum_ms        INTEGER NOT NULL DEFAULT 0,
                ttfa_valid_count   INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (bucket_5m, device_id, app_flavor, app_version, entry_type, domain)
            );
            CREATE TABLE IF NOT EXISTS v2_device_ingest_health (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id          TEXT NOT NULL,
                app_flavor         TEXT NOT NULL,
                bucket_5m          INTEGER NOT NULL,
                seq_delta          INTEGER NOT NULL DEFAULT 0,
                dropped_json       INTEGER NOT NULL DEFAULT 0,
                dropped_audio      INTEGER NOT NULL DEFAULT 0,
                received_ms        INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_v2_health_win ON v2_device_ingest_health(bucket_5m, device_id);
            CREATE TABLE IF NOT EXISTS v2_audio_audit_log (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                action             TEXT NOT NULL,
                target_device_id   TEXT,
                target_turn_id     TEXT,
                actor_role         TEXT NOT NULL,
                remote_addr        TEXT,
                ts_ms              INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS v2_store_meta (
                key                TEXT PRIMARY KEY,
                value              TEXT NOT NULL
            );
            """;

    static {
        StringBuilder raw = new StringBuilder("INSERT OR IGNORE INTO v2_raw_events (")
                .append(String.join(", ", RAW_COLUMNS)).append(") VALUES (")
                .append("?, ".repeat(RAW_COLUMNS.length));
        raw.setLength(raw.length() - 2);
        raw.append(")");
        INSERT_RAW_SQL = raw.toString();

        StringBuilder fact = new StringBuilder("INSERT INTO v2_turn_facts (")
                .append(String.join(", ", FACT_COLUMNS)).append(") VALUES (")
                .append("?, ".repeat(FACT_COLUMNS.length));
        fact.setLength(fact.length() - 2);
        fact.append(") ON CONFLICT(turn_id) DO UPDATE SET ");
        for (int i = 1; i < FACT_COLUMNS.length; i++) {
            if (i > 1) fact.append(", ");
            fact.append(FACT_COLUMNS[i]).append(" = excluded.").append(FACT_COLUMNS[i]);
        }
        SAVE_FACT_SQL = fact.toString();
    }

    private final String dbPath;
    private final Connection connection;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public SqliteTelemetryV2Store(String dbPath) {
        this.dbPath = dbPath;
        ensureParentDirectory(dbPath);
        try {
            this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            configureConnection(connection);
            initializeSchema(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot initialize Telemetry 2.0 store: " + dbPath, e);
        }
    }

    public SqliteTelemetryV2Store(Path dbPath) {
        this(dbPath.toString());
    }

    private static void ensureParentDirectory(String dbPath) {
        if (dbPath == null || dbPath.isBlank() || dbPath.equals(":memory:")
                || dbPath.startsWith("file:")) return;
        Path parent = Path.of(dbPath).toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("cannot create telemetry db dir: " + parent, e);
            }
        }
    }

    private static void configureConnection(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            try (ResultSet rs = st.executeQuery("PRAGMA journal_mode=WAL")) {
                rs.next();
            }
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA temp_store=MEMORY");
        }
    }

    private static void initializeSchema(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            for (String statement : SCHEMA.split(";")) {
                String sql = statement.trim();
                if (!sql.isEmpty()) st.execute(sql);
            }
        }
        // Additive migration for databases whose v2_raw_events predate the metadata columns.
        ensureColumn(c, "v2_raw_events", "device_model", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(c, "v2_raw_events", "app_flavor", "TEXT NOT NULL DEFAULT 'unknown'");
        ensureColumn(c, "v2_raw_events", "app_version", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(c, "v2_raw_events", "config_version", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(c, "v2_turn_facts", "reply_text", "TEXT");
    }

    private static void ensureColumn(Connection c, String table, String column, String type)
            throws SQLException {
        boolean found = false;
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    found = true;
                    break;
                }
            }
        }
        if (!found) {
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
            }
        }
    }

    // ---- transactions -----------------------------------------------------------------

    /** The single persistent writer connection. Only the writer thread may use it. */
    public Connection connection() {
        return connection;
    }

    public void begin() throws SQLException {
        connection.setAutoCommit(false);
    }

    public void commit() throws SQLException {
        connection.commit();
        connection.setAutoCommit(true);
    }

    public void rollback() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            LOG.warn("telemetry v2 rollback failed", e);
        }
        try {
            connection.setAutoCommit(true);
        } catch (SQLException e) {
            LOG.warn("telemetry v2 auto-commit restore failed", e);
        }
    }

    // ---- raw events -------------------------------------------------------------------

    @Override
    public long insertRawEvent(RawEventRow r) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                INSERT_RAW_SQL, Statement.RETURN_GENERATED_KEYS)) {
            int i = 1;
            ps.setString(i++, r.eventUid());
            ps.setString(i++, r.turnId());
            ps.setString(i++, r.sessionId());
            ps.setString(i++, r.deviceId());
            ps.setString(i++, r.deviceModel());
            ps.setString(i++, r.appFlavor());
            ps.setString(i++, r.appVersion());
            ps.setString(i++, r.configVersion());
            ps.setString(i++, r.spanId());
            ps.setString(i++, r.parentSpanId());
            ps.setString(i++, r.emitter());
            ps.setString(i++, r.stage());
            ps.setString(i++, r.phase());
            ps.setLong(i++, r.eventEpochMs());
            setNullableLong(ps, i++, r.deviceMonoMs());
            setNullableLong(ps, i++, r.durationMs());
            ps.setString(i++, r.level());
            ps.setString(i++, r.result());
            ps.setString(i++, r.reason());
            ps.setString(i++, r.domain());
            ps.setString(i++, r.operationId());
            ps.setString(i++, r.payloadJson());
            ps.setLong(i, r.receivedMs());
            if (ps.executeUpdate() == 0) return 0L;
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) return keys.getLong(1);
            }
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }

    @Override
    public List<RawEventRow> findRawEventsByTurn(String turnId) throws SQLException {
        String sql = "SELECT id, " + String.join(", ", RAW_COLUMNS)
                + " FROM v2_raw_events WHERE turn_id = ? ORDER BY id ASC";
        List<RawEventRow> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new RawEventRow(
                            rs.getLong("id"),
                            rs.getString("event_uid"),
                            rs.getString("turn_id"),
                            rs.getString("session_id"),
                            rs.getString("device_id"),
                            rs.getString("device_model"),
                            rs.getString("app_flavor"),
                            rs.getString("app_version"),
                            rs.getString("config_version"),
                            rs.getString("span_id"),
                            rs.getString("parent_span_id"),
                            rs.getString("emitter"),
                            rs.getString("stage"),
                            rs.getString("phase"),
                            rs.getLong("event_epoch_ms"),
                            nullableLong(rs, "device_mono_ms"),
                            nullableLong(rs, "duration_ms"),
                            rs.getString("level"),
                            rs.getString("result"),
                            rs.getString("reason"),
                            rs.getString("domain"),
                            rs.getString("operation_id"),
                            rs.getString("payload_json"),
                            rs.getLong("received_ms")));
                }
            }
        }
        return rows;
    }

    @Override
    public boolean hasReducibleEvents(String turnId) throws SQLException {
        String sql = "SELECT EXISTS(SELECT 1 FROM v2_raw_events WHERE turn_id = ?"
                + " AND stage NOT IN ('navigation_operation','navigation_handshake'))";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) != 0;
            }
        }
    }

    // ---- turn facts -------------------------------------------------------------------

    @Override
    public TurnFact findTurnFact(String turnId) throws SQLException {
        String sql = "SELECT " + String.join(", ", FACT_COLUMNS)
                + " FROM v2_turn_facts WHERE turn_id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, turnId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapFact(rs) : null;
            }
        }
    }

    @Override
    public void saveTurnFact(TurnFact f) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(SAVE_FACT_SQL)) {
            int i = 1;
            ps.setString(i++, f.turnId());
            ps.setString(i++, f.sessionId());
            ps.setString(i++, f.deviceId());
            ps.setString(i++, f.deviceModel());
            ps.setString(i++, f.appFlavor());
            ps.setString(i++, f.appVersion());
            ps.setString(i++, f.configVersion());
            ps.setString(i++, f.entryType());
            ps.setString(i++, f.domain());
            ps.setString(i++, f.operationId());
            ps.setLong(i++, f.startEpochMs());
            setNullableLong(ps, i++, f.endEpochMs());
            ps.setLong(i++, f.bucket5m());
            ps.setString(i++, f.arbiterState());
            ps.setString(i++, f.executionState());
            ps.setString(i++, f.playbackState());
            ps.setString(i++, f.primaryFailure());
            ps.setString(i++, f.finalRoute());
            ps.setString(i++, f.cloudRoute());
            ps.setString(i++, f.ttsCacheState());
            ps.setString(i++, f.bargeInType());
            setNullableLong(ps, i++, f.ttfrMs());
            setNullableLong(ps, i++, f.ttfaMs());
            setNullableLong(ps, i++, f.localNluMs());
            setNullableLong(ps, i++, f.cloudAsrMs());
            setNullableLong(ps, i++, f.llmTotalMs());
            setNullableLong(ps, i++, f.llmTtftMs());
            setNullableLong(ps, i++, f.arbiterWaitMs());
            setNullableLong(ps, i++, f.ttsSynthMs());
            setNullableLong(ps, i++, f.ttsStartupMs());
            ps.setString(i++, f.latencyState());
            ps.setInt(i++, f.hasLateEvent() ? 1 : 0);
            ps.setInt(i++, f.hasBadPayload() ? 1 : 0);
            ps.setInt(i++, f.hasConflict() ? 1 : 0);
            setNullableLong(ps, i++, f.clockSkewMs());
            ps.setString(i++, f.asrCloud());
            ps.setString(i++, f.asrLocal());
            ps.setString(i++, f.replyText());
            ps.setString(i++, f.audioPath());
            ps.setLong(i++, f.revision());
            ps.setLong(i++, f.createdMs());
            ps.setLong(i, f.updatedMs());
            ps.executeUpdate();
        }
    }

    private static TurnFact mapFact(ResultSet rs) throws SQLException {
        return new TurnFact(
                rs.getString("turn_id"),
                rs.getString("session_id"),
                rs.getString("device_id"),
                rs.getString("device_model"),
                rs.getString("app_flavor"),
                rs.getString("app_version"),
                rs.getString("config_version"),
                rs.getString("entry_type"),
                rs.getString("domain"),
                rs.getString("operation_id"),
                rs.getLong("start_epoch_ms"),
                nullableLong(rs, "end_epoch_ms"),
                rs.getLong("bucket_5m"),
                rs.getString("arbiter_state"),
                rs.getString("execution_state"),
                rs.getString("playback_state"),
                rs.getString("primary_failure"),
                rs.getString("final_route"),
                rs.getString("cloud_route"),
                rs.getString("tts_cache_state"),
                rs.getString("barge_in_type"),
                nullableLong(rs, "ttfr_ms"),
                nullableLong(rs, "ttfa_ms"),
                nullableLong(rs, "local_nlu_ms"),
                nullableLong(rs, "cloud_asr_ms"),
                nullableLong(rs, "llm_total_ms"),
                nullableLong(rs, "llm_ttft_ms"),
                nullableLong(rs, "arbiter_wait_ms"),
                nullableLong(rs, "tts_synth_ms"),
                nullableLong(rs, "tts_startup_ms"),
                rs.getString("latency_state"),
                rs.getInt("has_late_event") != 0,
                rs.getInt("has_bad_payload") != 0,
                rs.getInt("has_conflict") != 0,
                nullableLong(rs, "clock_skew_ms"),
                rs.getString("asr_cloud"),
                rs.getString("asr_local"),
                rs.getString("reply_text"),
                rs.getString("audio_path"),
                rs.getLong("revision"),
                rs.getLong("created_ms"),
                rs.getLong("updated_ms"));
    }

    @Override
    public void applyRollupDelta(TurnFact before, TurnFact after) throws SQLException {
        RollupUpdater.apply(connection, before, after);
    }

    /**
     * Monotonic materialization version kept in the same transaction as fact/rollup writes.
     * Query-side aggregate caches use it as an O(1) freshness token (no fact-table scan).
     */
    public void bumpFactsVersion() throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO v2_store_meta(key, value) VALUES('facts_version', '1') "
                        + "ON CONFLICT(key) DO UPDATE SET value = CAST(value AS INTEGER) + 1")) {
            ps.executeUpdate();
        }
    }

    @Override
    public boolean updateTurnAudioPath(String turnId, String audioPath, long updatedMs)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE v2_turn_facts SET audio_path = ?, updated_ms = ?, revision = revision + 1"
                        + " WHERE turn_id = ?")) {
            ps.setString(1, audioPath);
            ps.setLong(2, updatedMs);
            ps.setString(3, turnId);
            return ps.executeUpdate() > 0;
        }
    }

    // ---- domain operations / sessions / health / audit --------------------------------

    @Override
    public void insertDomainOperation(DomainOperation op) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO v2_domain_operations (operation_uid, turn_id, device_id,"
                        + " app_flavor, app_version, domain, operation_name, outcome, duration_ms,"
                        + " finished_epoch_ms, created_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, op.operationUid());
            ps.setString(2, op.turnId());
            ps.setString(3, op.deviceId());
            ps.setString(4, op.appFlavor());
            ps.setString(5, op.appVersion());
            ps.setString(6, op.domain());
            ps.setString(7, op.operationName());
            ps.setString(8, op.outcome());
            setNullableLong(ps, 9, op.durationMs());
            ps.setLong(10, op.finishedEpochMs());
            ps.setLong(11, op.createdMs());
            ps.executeUpdate();
        }
    }

    @Override
    public void upsertSession(SessionRow s) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO v2_sessions (session_id, device_id, device_model, app_flavor,
                    app_version, config_version, network_type, connected_ms, last_active_ms,
                    reconnect_count, clock_offset_ms, rtt_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(session_id) DO UPDATE SET
                    device_id = CASE WHEN excluded.device_id <> '' THEN excluded.device_id
                                     ELSE v2_sessions.device_id END,
                    device_model = CASE WHEN excluded.device_model <> '' THEN excluded.device_model
                                        ELSE v2_sessions.device_model END,
                    app_flavor = CASE WHEN excluded.app_flavor NOT IN ('', 'unknown')
                                      THEN excluded.app_flavor ELSE v2_sessions.app_flavor END,
                    app_version = CASE WHEN excluded.app_version <> '' THEN excluded.app_version
                                       ELSE v2_sessions.app_version END,
                    config_version = CASE WHEN excluded.config_version <> ''
                                          THEN excluded.config_version ELSE v2_sessions.config_version END,
                    network_type = CASE WHEN excluded.network_type <> '' THEN excluded.network_type
                                        ELSE v2_sessions.network_type END,
                    connected_ms = COALESCE(v2_sessions.connected_ms, excluded.connected_ms),
                    last_active_ms = MAX(v2_sessions.last_active_ms, excluded.last_active_ms),
                    reconnect_count = v2_sessions.reconnect_count + excluded.reconnect_count,
                    clock_offset_ms = COALESCE(excluded.clock_offset_ms, v2_sessions.clock_offset_ms),
                    rtt_ms = COALESCE(excluded.rtt_ms, v2_sessions.rtt_ms)
                """)) {
            ps.setString(1, s.sessionId());
            ps.setString(2, s.deviceId());
            ps.setString(3, s.deviceModel());
            ps.setString(4, s.appFlavor());
            ps.setString(5, s.appVersion());
            ps.setString(6, s.configVersion());
            ps.setString(7, s.networkType());
            setNullableLong(ps, 8, s.connectedMs());
            ps.setLong(9, s.lastActiveMs());
            ps.setLong(10, s.reconnectCount());
            setNullableLong(ps, 11, s.clockOffsetMs());
            setNullableLong(ps, 12, s.rttMs());
            ps.executeUpdate();
        }
    }

    @Override
    public void insertIngestHealth(IngestHealthRow h) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO v2_device_ingest_health (device_id, app_flavor, bucket_5m,"
                        + " seq_delta, dropped_json, dropped_audio, received_ms)"
                        + " VALUES (?,?,?,?,?,?,?)")) {
            ps.setString(1, h.deviceId());
            ps.setString(2, h.appFlavor());
            ps.setLong(3, h.bucket5m());
            ps.setLong(4, h.seqDelta());
            ps.setLong(5, h.droppedJson());
            ps.setLong(6, h.droppedAudio());
            ps.setLong(7, h.receivedMs());
            ps.executeUpdate();
        }
    }

    @Override
    public void insertAudioAudit(String action, String targetDeviceId, String targetTurnId,
                                 String actorRole, String remoteAddr, long tsMs) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO v2_audio_audit_log (action, target_device_id, target_turn_id,"
                        + " actor_role, remote_addr, ts_ms) VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, action == null ? "" : action);
            ps.setString(2, targetDeviceId);
            ps.setString(3, targetTurnId);
            ps.setString(4, actorRole == null ? "" : actorRole);
            ps.setString(5, remoteAddr);
            ps.setLong(6, tsMs);
            ps.executeUpdate();
        }
    }

    // ---- retention --------------------------------------------------------------------

    @Override
    public void cleanupOlderThan(long cutoffMs) throws SQLException {
        boolean ownTransaction = connection.getAutoCommit();
        if (ownTransaction) connection.setAutoCommit(false);
        try {
            // Facts are retained by last update; raw/ops/health by their ingest timestamps.
            executeDelete("DELETE FROM v2_turn_facts WHERE updated_ms < ?", cutoffMs);
            executeDelete("DELETE FROM v2_raw_events WHERE received_ms < ?", cutoffMs);
            executeDelete("DELETE FROM v2_domain_operations WHERE created_ms < ?", cutoffMs);
            executeDelete("DELETE FROM v2_device_ingest_health WHERE received_ms < ?", cutoffMs);
            executeDelete("DELETE FROM v2_metric_rollups_5m WHERE bucket_5m < ?", cutoffMs);
            // Rebuild Gold from the surviving Silver facts: guarantees the additive invariant
            // even when a late event refreshed a fact in an older bucket.
            RollupUpdater.rebuildFromFacts(connection);
            if (ownTransaction) connection.commit();
        } catch (SQLException e) {
            if (ownTransaction) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
            }
            throw e;
        } finally {
            if (ownTransaction) connection.setAutoCommit(true);
        }
        checkpointPassive();
    }

    private void executeDelete(String sql, long cutoffMs) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, cutoffMs);
            ps.executeUpdate();
        }
    }

    /** Best-effort WAL checkpoint after retention cleanup; never fails the cleanup. */
    public void checkpointPassive() {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(PASSIVE)")) {
            while (rs.next()) {
                // consume the single result row
            }
        } catch (SQLException e) {
            LOG.debug("telemetry v2 passive checkpoint failed", e);
        }
    }

    // ---- lifecycle --------------------------------------------------------------------

    @Override
    public String dbPath() {
        return dbPath;
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() throws SQLException {
        if (closed.compareAndSet(false, true)) connection.close();
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value)
            throws SQLException {
        if (value == null) ps.setNull(index, Types.INTEGER);
        else ps.setLong(index, value);
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
