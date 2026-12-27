package com.autovoice.server.telemetry;

import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One read transaction per response. No writer-queue tasks, no cross-request snapshot cache. */
final class QualityQueryService {
    record Page(String snapshot, int page, long total, List<QualityFact> items) {}
    record Evidence(long id, String stage, long tsMs, String level, Map<String,Object> payload, boolean matched) {}
    record Detail(String snapshot, QualityFact fact, List<Evidence> events) {}
    static final class Changed extends RuntimeException {}
    static final class Missing extends RuntimeException {}
    static final class Busy extends RuntimeException {}
    private final Semaphore permits = new Semaphore(2);
    @FunctionalInterface
    private interface Reader {
        Connection open() throws SQLException;
    }
    private final Reader reader;

    private final boolean transcripts;
    QualityQueryService(SqliteTelemetryStore store) { this(store, false); }
    QualityQueryService(SqliteTelemetryStore store, boolean transcripts) {
        this.reader = store::qualityRead;
        this.transcripts = transcripts;
    }

    private String display(String value) {
        if (value == null || value.isBlank()) return null;
        return transcripts ? value : "[redacted]";
    }

    // Hydrate only the requested page in the original read transaction. Summary
    // aggregation and the snapshot digest never receive recognition text.
    private void recognition(Connection c, List<QualityFact> facts) throws SQLException {
        if (facts.isEmpty()) return;
        var positions = new HashMap<String,Integer>();
        var placeholders = String.join(",", Collections.nCopies(facts.size(), "?"));
        try (var ps = c.prepareStatement("SELECT utterance_id,asr_cloud,asr_local FROM rounds WHERE utterance_id IN ("
                + placeholders + ")")) {
            for (int i = 0; i < facts.size(); i++) {
                String id = facts.get(i).utteranceId();
                positions.put(id, i);
                ps.setString(i + 1, id);
            }
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    int i = positions.get(rs.getString(1));
                    facts.set(i, facts.get(i).withRecognition(display(rs.getString(2)), display(rs.getString(3))));
                }
            }
        }
    }

    private interface Read<T> { T run(Connection c) throws SQLException; }

    private <T> T read(Read<T> work) {
        if (!permits.tryAcquire()) throw new Busy();
        try (var c = reader.open()) {
            long deadline = System.nanoTime() + 5_000_000_000L;
            org.sqlite.ProgressHandler.setHandler(c, 10000, new org.sqlite.ProgressHandler() {
                protected int progress() { return System.nanoTime() > deadline ? 1 : 0; }
            });
            return work.run(c);
        } catch (SQLException e) {
            if (Set.of(5,6,9).contains(e.getErrorCode())) throw new Busy();
            throw new IllegalStateException("quality read failed",e);
        } finally {
            permits.release();
        }
    }

    Map<String,Object> summary(QualityWindow w) {
        return read(c -> {
            var devices = new ArrayList<String>();
            try (var ps = c.prepareStatement("""
                    SELECT DISTINCT device_id FROM rounds WHERE source='button'
                    AND start_ms >= ? AND start_ms < ? AND start_ms > 0 AND trim(device_id) <> ''
                    ORDER BY device_id
                    """)) {
                ps.setLong(1,w.from());
                ps.setLong(2,w.to());
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) devices.add(rs.getString(1));
                }
            }
            var counts = new QualityAccumulator();
            long missing = missingStart(c,w);
            return counts.finish(w,scan(c,w,missing,counts::accept),missing,devices);
        });
    }

    Page rounds(QualityWindow w, String snapshot, QualityFilter filter, int page) {
        if (page < 1) throw new IllegalArgumentException();
        return read(c -> {
            var items = new ArrayList<QualityFact>();
            long[] total = {0};
            String actual = scan(c,w,missingStart(c,w),f -> {
                if (filter.matches(f) && total[0]++ / 50 == page - 1L) items.add(f);
            });
            if (!actual.equals(snapshot)) throw new Changed();
            recognition(c, items);
            return new Page(actual,page,total[0],items);
        });
    }

    Detail detail(QualityWindow w, String snapshot, String id) {
        return read(c -> {
            var selected = new ArrayList<QualityFact>(1);
            String actual = scan(c,w,missingStart(c,w),f -> {
                if (id.equals(f.utteranceId())) selected.add(f);
            });
            if (selected.isEmpty()) throw new Missing();
            if (!actual.equals(snapshot)) throw new Changed();
            recognition(c, selected);
            var fact = selected.getFirst();
            var events = new ArrayList<Evidence>();
            try (var ps = c.prepareStatement("SELECT * FROM events WHERE utterance_id=? ORDER BY ts_ms,id")) {
                ps.setString(1,id);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String stage = rs.getString("stage");
                        var payload = SqliteTelemetryStore.parsePayload(rs.getString("payload_json"), transcripts);
                        events.add(new Evidence(rs.getLong("id"),stage,rs.getLong("ts_ms"),rs.getString("level"),
                                payload,matches(fact,stage,payload == null ? Map.of() : payload)));
                    }
                }
            }
            return new Detail(actual,fact,events);
        });
    }

    private static boolean matches(QualityFact fact, String stage, Map<String,Object> payload) {
        var one = new QualityReducer("",null,1,null);
        one.add(0,stage,Objects.toString(payload.get("reason"),null),Objects.toString(payload.get("route"),null),
                Objects.toString(payload.get("result"),null),Objects.toString(payload.get("event"),null),false);
        var e = one.finish();
        return switch (stage) {
            case "device_arbiter" -> fact.arbiter().equals(e.arbiter());
            case "execute" -> fact.execution().equals(e.execution());
            case "tts_play_request","tts_play_start","tts_play_end","tts_play_interrupted" -> fact.playback().equals(e.playback());
            default -> false;
        };
    }

    private static long missingStart(Connection c, QualityWindow w) throws SQLException {
        try (var ps = c.prepareStatement("""
                SELECT count(*) FROM rounds WHERE source='button' AND (start_ms IS NULL OR start_ms <= 0)
                AND created_ms >= ? AND created_ms < ? AND (? IS NULL OR device_id=?)
                """)) {
            bind(ps,w);
            try (var rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        }
    }

    private static void bind(PreparedStatement ps, QualityWindow w) throws SQLException {
        ps.setLong(1,w.from());
        ps.setLong(2,w.to());
        ps.setString(3,w.device());
        ps.setString(4,w.device());
    }

    private static final String SCAN = """
            SELECT r.utterance_id,r.device_id,r.start_ms,r.end_ms,e.id,e.ts_ms,e.stage,
                   CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.reason') END,
                   CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.route') END,
                   CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.result') END,
                   CASE WHEN json_valid(e.payload_json) THEN json_extract(e.payload_json,'$.event') END,
                   json_valid(e.payload_json)
            FROM rounds r LEFT JOIN events e USING(utterance_id)
            WHERE r.source='button' AND r.start_ms >= ? AND r.start_ms < ? AND r.start_ms > 0
                AND (? IS NULL OR r.device_id=?)
            ORDER BY r.start_ms DESC,r.utterance_id DESC,e.id ASC
            """;

    private static String scan(Connection c, QualityWindow w, long missing, Consumer<QualityFact> sink) throws SQLException {
        var hash = new Snapshot();
        hash.fields("v1",w.device(),w.from(),w.to(),missing);
        try (var ps = c.prepareStatement(SCAN)) {
            bind(ps,w);
            try (var rs = ps.executeQuery()) {
                QualityReducer reducer = null;
                String previous = null;
                while (rs.next()) {
                    String id = rs.getString(1);
                    if (reducer == null || !Objects.equals(id,previous)) {
                        if (reducer != null) sink.accept(reducer.finish());
                        previous = id;
                        long start = rs.getLong(3);
                        Long end = rs.getLong(4);
                        if (rs.wasNull()) end = null;
                        String device = rs.getString(2);
                        hash.fields("round",id,device,start,end);
                        reducer = new QualityReducer(id,device,start,end);
                    }
                    long eventId = rs.getLong(5);
                    if (rs.wasNull()) continue;
                    String stage = rs.getString(7), reason = rs.getString(8), route = rs.getString(9);
                    String result = rs.getString(10), event = rs.getString(11);
                    boolean bad = !rs.getBoolean(12);
                    hash.fields("event",eventId,rs.getLong(6),stage,reason,route,result,event,bad);
                    reducer.add(eventId,stage,reason,route,result,event,bad);
                }
                if (reducer != null) sink.accept(reducer.finish());
            }
        }
        return HexFormat.of().formatHex(hash.digest.digest());
    }

    private static final class Snapshot {
        final MessageDigest digest;
        Snapshot() {
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        }
        void fields(Object... fields) {
            for (Object value : fields) {
                if (value == null) { digest.update((byte)0); continue; }
                digest.update((byte)(value instanceof String ? 1 : value instanceof Boolean ? 2 : 3));
                byte[] b = value.toString().getBytes(UTF_8);
                for (int i=24; i>=0; i-=8) digest.update((byte)(b.length >>> i));
                digest.update(b);
            }
        }
    }
}
