package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
import java.util.stream.Collectors;

/**
 * SQLite 存储封装（JDBC 短连接）：rounds（每轮聚合行）+ events（阶段明细行）。
 * 写操作由 {@link TelemetryService} 单写线程串行调用；读可直连（PRAGMA busy_timeout=5000
 * 兜底并发写等待）。schema 见 CREATE TABLE（与 spec 一致，events.payload_json 为 JSON 文本）。
 */
public class SqliteTelemetryStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final String dbPath;

    public SqliteTelemetryStore(String dbPath) {
        this.dbPath = dbPath;
    }

    /** 建库（含父目录）+ 建表 + 索引；构造后调用一次。 */
    public void init() {
        Path p = Path.of(dbPath);
        Path parent = p.toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("cannot create db dir: " + parent, e);
            }
        }
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS rounds (
                      utterance_id TEXT PRIMARY KEY,
                      session_id TEXT, device_id TEXT, source TEXT,
                      start_ms INTEGER, end_ms INTEGER,
                      local_decision TEXT, cloud_decision TEXT, final_decision TEXT,
                      asr_local TEXT, asr_cloud TEXT, llm_reply TEXT,
                      execute_result TEXT, tts_text TEXT, tts_cache_hit INTEGER,
                      playback_result TEXT, audio_path TEXT,
                      created_ms INTEGER
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS events (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      utterance_id TEXT NOT NULL,
                      stage TEXT NOT NULL, ts_ms INTEGER NOT NULL,
                      level TEXT NOT NULL, payload_json TEXT,
                      session_id TEXT, record_id TEXT, seq INTEGER
                    )
                    """);
            // Additive migration for databases created before telemetry identity existed.
            ensureColumn(c, "events", "session_id", "TEXT");
            ensureColumn(c, "events", "record_id", "TEXT");
            ensureColumn(c, "events", "seq", "INTEGER");
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_utt ON events(utterance_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_round_seq ON events(utterance_id, seq)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_navigation_hello ON events(ts_ms) WHERE stage='navigation_handshake'");
            st.execute("CREATE INDEX IF NOT EXISTS idx_quality_window ON rounds(source,start_ms,utterance_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_rounds_created ON rounds(created_ms)");
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_navigation_terminal_time ON events(ts_ms)
                    WHERE stage = 'navigation_operation'
                    """);
        } catch (SQLException e) {
            throw new IllegalStateException("telemetry schema init failed: " + dbPath, e);
        }
    }

    private Connection connect() throws SQLException {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
        }
        return c;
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

    /**
     * 合并写入聚合行：提供的字段集合插入（首见）或更新（已存在），未提供的列保持不动
     * （对应 brief 的 INSERT ... ON CONFLICT(utterance_id) DO UPDATE）。fields 为空时仅
     * 保证行存在（INSERT OR IGNORE）。导航操作终态的轮次归属在首次写入后固定。
     */
    public void upsertRound(String utteranceId, Map<String, Object> fields) {
        if (fields == null || fields.isEmpty()) {
            try (Connection c = connect();
                 PreparedStatement ps = c.prepareStatement(
                         "INSERT OR IGNORE INTO rounds (utterance_id) VALUES (?)")) {
                ps.setString(1, utteranceId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("upsertRound(empty) failed: " + utteranceId, e);
            }
            return;
        }
        List<String> cols = new ArrayList<>(fields.keySet());
        String sql = "INSERT INTO rounds (utterance_id, " + String.join(", ", cols) + ") VALUES (?"
                + ", ?".repeat(cols.size()) + ") ON CONFLICT(utterance_id) DO UPDATE SET "
                + cols.stream().map(k -> k + "=excluded." + k).collect(Collectors.joining(", "))
                + " WHERE rounds.source IS NOT 'navigation'";
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, utteranceId);
            for (String k : cols) {
                ps.setObject(i++, fields.get(k));
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("upsertRound failed: " + utteranceId, e);
        }
    }

    public void insertEvent(String utteranceId, TelemetryEvent e) {
        String payloadJson = null;
        if (e.payload() != null) {
            try {
                payloadJson = MAPPER.writeValueAsString(e.payload());
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("event payload serialization failed: " + utteranceId, ex);
            }
        }
        try (Connection c = connect();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO events (utterance_id, stage, ts_ms, level, payload_json,"
                             + " session_id, record_id, seq) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setString(1, utteranceId);
            ps.setString(2, e.stage());
            ps.setLong(3, e.tsMs());
            ps.setString(4, e.level());
            ps.setString(5, payloadJson);
            ps.setString(6, blankToNull(e.sessionId()));
            ps.setString(7, blankToNull(e.recordId()));
            if (e.seq() == null) ps.setNull(8, java.sql.Types.INTEGER);
            else ps.setLong(8, e.seq());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("insertEvent failed: " + utteranceId, ex);
        }
    }

    /** 单轮明细：round 行不存在 → null；events 按 ts_ms 升序。 */
    public RoundDetail queryRound(String utteranceId) {
        RoundSummary summary = null;
        String roundSessionId = null;
        try (Connection c = connect()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM rounds WHERE utterance_id = ?")) {
                ps.setString(1, utteranceId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        summary = mapRound(rs);
                        roundSessionId = rs.getString("session_id");
                    }
                }
            }
            if (summary == null) {
                return null;
            }
            List<TelemetryEvent> events = new ArrayList<>();
            // Events with a source-local seq are ordered by seq (clock-offset independent).
            // Legacy rows and server-side events without a seq follow in timestamp/insertion order.
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT stage, ts_ms, level, payload_json, session_id, record_id, seq"
                            + " FROM events WHERE utterance_id = ?"
                            + " ORDER BY CASE WHEN seq IS NULL THEN 1 ELSE 0 END, seq ASC, ts_ms ASC, id ASC")) {
                ps.setString(1, utteranceId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String sessionId = rs.getString("session_id");
                        if (sessionId == null || sessionId.isBlank()) sessionId = roundSessionId;
                        String recordId = rs.getString("record_id");
                        if (recordId == null || recordId.isBlank()) recordId = utteranceId;
                        long seqValue = rs.getLong("seq");
                        Long seq = rs.wasNull() ? null : seqValue;
                        events.add(new TelemetryEvent(rs.getString("stage"), rs.getLong("ts_ms"),
                                rs.getString("level"), parsePayload(rs.getString("payload_json")),
                                "", sessionId == null ? "" : sessionId, "", "", "", "", "",
                                sessionId == null ? "" : sessionId, recordId, seq));
                    }
                }
            }
            return new RoundDetail(summary, events);
        } catch (SQLException e) {
            throw new IllegalStateException("queryRound failed: " + utteranceId, e);
        }
    }

    /**
     * 轮次列表（设备/时间过滤）。时间轴取 start_ms（缺省回退 created_ms）：轮次实际发生的
     * 时刻对面板更有意义；聚合统计字段（event 数、末事件时刻）在 RoundSummary 固定字段集
     * 之外，面板侧可从 detail 取得。
     */
    public List<RoundSummary> queryRounds(String device, long fromMs, long toMs) {
        StringBuilder sql = new StringBuilder(
                "SELECT * FROM rounds WHERE COALESCE(start_ms, created_ms, 0) >= ?"
                        + " AND COALESCE(start_ms, created_ms, 0) <= ?");
        List<Object> params = new ArrayList<>();
        params.add(fromMs);
        params.add(toMs);
        if (device != null && !device.isBlank()) {
            sql.append(" AND device_id = ?");
            params.add(device);
        }
        sql.append(" ORDER BY COALESCE(start_ms, created_ms, 0) DESC, utterance_id DESC");
        List<RoundSummary> out = new ArrayList<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapRound(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("queryRounds failed", e);
        }
    }

    /**
     * The first valid event per operation ID wins, including when a later replay crosses a
     * window boundary. Compute nearest-rank percentiles in SQLite and return only aggregates.
     */
    NavigationStatistics queryNavigationStatistics(String device, long fromMs, long toMs) {
        String deviceFilter = device == null || device.isBlank() ? "" : "AND r.device_id = ?";
        String sql = """
                WITH terminal AS (
                    SELECT json_extract(e.payload_json, '$.operation') AS operation,
                           json_extract(e.payload_json, '$.result') AS outcome,
                           json_extract(e.payload_json, '$.durationMs') AS duration
                    FROM events e JOIN rounds r USING (utterance_id)
                    WHERE e.stage = 'navigation_operation' AND e.ts_ms BETWEEN ? AND ?
                        AND r.source = 'navigation' AND trim(r.device_id) <> ''
                        %s
                        AND %s
                        AND NOT EXISTS (
                            SELECT 1 FROM events prior
                            WHERE prior.utterance_id = e.utterance_id AND prior.id < e.id
                                AND prior.stage = 'navigation_operation' AND %s
                        )
                ),
                ranked AS (
                    SELECT *, row_number() OVER (PARTITION BY operation ORDER BY duration) AS rank,
                              count(*) OVER (PARTITION BY operation) AS total
                    FROM terminal
                )
                SELECT operation, outcome, count(*) AS outcome_count,
                       max(CASE WHEN rank = (total + 1) / 2 THEN duration END) AS p50,
                       max(CASE WHEN rank = (total * 95 + 99) / 100 THEN duration END) AS p95
                FROM ranked GROUP BY operation, outcome ORDER BY operation
                """.formatted(deviceFilter, validNavigationTerminal("e"), validNavigationTerminal("prior"));
        Map<String, NavigationStatistics.Counts> operations = new LinkedHashMap<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, fromMs);
            ps.setLong(2, toMs);
            if (!deviceFilter.isEmpty()) ps.setString(3, device);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    operations.computeIfAbsent(rs.getString("operation"), NavigationStatistics.Counts::new)
                            .add(rs.getString("outcome"), rs.getLong("outcome_count"),
                                    rs.getLong("p50"), rs.getLong("p95"));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("queryNavigationStatistics failed", e);
        }
        return new NavigationStatistics(fromMs, toMs, operations.values().stream()
                .map(NavigationStatistics.Counts::summarize).toList(),
                deviceFilter.isEmpty() ? handshakes(fromMs,toMs) : null);
    }

    private Map<String,Long> handshakes(long fromMs, long toMs) {
        var counts = new LinkedHashMap<String,Long>();
        for (String key : List.of("navigation_proposal_v1","legacy","declined")) counts.put(key,0L);
        try (var c = connect(); var q = c.prepareStatement("""
                SELECT json_extract(payload_json,'$.protocol') AS protocol, count(distinct utterance_id) AS n
                FROM events WHERE stage='navigation_handshake' AND ts_ms BETWEEN ? AND ?
                AND json_valid(payload_json) GROUP BY protocol
                """)) {
            q.setLong(1,fromMs);
            q.setLong(2,toMs);
            try (var rows = q.executeQuery()) {
                while (rows.next()) counts.replace(rows.getString("protocol"),rows.getLong("n"));
            }
            return Map.copyOf(counts);
        } catch (SQLException e) {
            throw new IllegalStateException("query navigation handshakes failed", e);
        }
    }

    private static String validNavigationTerminal(String alias) {
        // CASE guards the JSON functions even if a legacy row has an invalid JSON payload.
        return """
                CASE WHEN json_valid(%1$s.payload_json) AND %1$s.ts_ms >= 0 THEN
                    json_extract(%1$s.payload_json, '$.operation') IN (%2$s)
                    AND json_extract(%1$s.payload_json, '$.result') IN (%3$s)
                    AND json_type(%1$s.payload_json, '$.durationMs') = 'integer'
                    AND json_extract(%1$s.payload_json, '$.durationMs') BETWEEN 0 AND %4$d
                ELSE 0 END
                """.formatted(alias, sqlEnum(NavigationStatistics.OPERATIONS),
                sqlEnum(NavigationStatistics.OUTCOMES), NavigationStatistics.MAX_DURATION_MS);
    }

    private static String sqlEnum(List<String> values) {
        return values.stream().map(value -> "'" + value + "'").collect(Collectors.joining(", "));
    }

    /** 删 created_ms < cutoff 的 rounds+events 行，返回被删 utterance_id 供音频文件联动清理。 */
    public Set<String> deleteOlderThan(long cutoffMs) {
        Set<String> ids = new HashSet<>();
        try (Connection c = connect()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT utterance_id FROM rounds WHERE created_ms < ?")) {
                ps.setLong(1, cutoffMs);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
            }
            if (!ids.isEmpty()) {
                c.setAutoCommit(false);
                try (PreparedStatement dr = c.prepareStatement("DELETE FROM rounds WHERE utterance_id = ?");
                     PreparedStatement de = c.prepareStatement("DELETE FROM events WHERE utterance_id = ?")) {
                    for (String id : ids) {
                        dr.setString(1, id);
                        dr.executeUpdate();
                        de.setString(1, id);
                        de.executeUpdate();
                    }
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            }
            return ids;
        } catch (SQLException e) {
            throw new IllegalStateException("deleteOlderThan failed: cutoff=" + cutoffMs, e);
        }
    }

    private static RoundSummary mapRound(ResultSet rs) throws SQLException {
        int hit = rs.getInt("tts_cache_hit");
        Boolean ttsCacheHit = rs.wasNull() ? null : hit != 0;
        return new RoundSummary(rs.getString("utterance_id"), rs.getString("device_id"),
                rs.getString("source"), rs.getLong("start_ms"), rs.getLong("end_ms"),
                rs.getString("local_decision"), rs.getString("cloud_decision"),
                rs.getString("final_decision"), ttsCacheHit, rs.getString("playback_result"),
                rs.getString("audio_path"));
    }

    // Persist WAL only on opt-in installations with local storage. Long snapshots must not
    // stall the single writer. Backups must use SQLite backup, not a copy of the main file.
    void enableQualityReads() {
        try (var c = connect(); var st = c.createStatement();
             var rs = st.executeQuery("PRAGMA journal_mode=WAL")) {
            if (!rs.next() || !"wal".equalsIgnoreCase(rs.getString(1)))
                throw new IllegalStateException("quality requires SQLite WAL on local storage");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot configure quality reads",e);
        }
    }

    Connection qualityRead() throws SQLException {
        Connection c = connect();
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA query_only=ON");
            c.setAutoCommit(false);
            return c;
        } catch (SQLException e) {
            c.close();
            throw e;
        }
    }

    static Map<String, Object> parsePayload(String json) {
        return parsePayload(json, false);
    }

    static Map<String, Object> parsePayload(String json, boolean quality) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Map<String,Object> payload = MAPPER.readValue(json, MAP_TYPE);
            if (!quality && payload != null) payload.remove("qualityPlaces");
            return payload;
        } catch (IOException e) {
            return Map.of("_parse_error", "invalid payload");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
