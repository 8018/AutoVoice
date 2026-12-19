package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Shared fixtures for the Telemetry 2.0 engine tests. */
final class TelemetryV2TestSupport {

    static final String SESSION = "s1";
    static final String DEVICE = "dev-1";
    static final String MODEL = "Xiaomi 14";
    static final String FLAVOR = "open";
    static final String APP_VERSION = "1.5.0";
    static final String CONFIG = "cfg-1";
    static final String TURN = "turn-1";

    private TelemetryV2TestSupport() {
    }

    static TelemetryProperties props(Path db, boolean transcriptCapture) {
        return new TelemetryProperties(true, db.toString(),
                db.toAbsolutePath().getParent().resolve("audio").toString(), 7,
                "access-token", "admin-token", false, 1024L, "viewer-token", true,
                transcriptCapture);
    }

    static RawEv raw(long id, String uid, String turn, String stage, long epoch, Long mono) {
        return new RawEv(id, uid, turn, stage, epoch, mono);
    }

    /** Fluent builder for a stored raw event row. */
    static final class RawEv {
        final long id;
        final String uid;
        final String turn;
        final String stage;
        final long epoch;
        final Long mono;
        String session = SESSION;
        String device = DEVICE;
        String model = MODEL;
        String flavor = FLAVOR;
        String appVersion = APP_VERSION;
        String configVersion = CONFIG;
        String spanId;
        String parentSpanId;
        String emitter = "client";
        String phase = "point";
        String level = "info";
        String result;
        String reason;
        String domain;
        String operationId;
        Long duration;
        String payload = "{}";
        long received;

        RawEv(long id, String uid, String turn, String stage, long epoch, Long mono) {
            this.id = id;
            this.uid = uid;
            this.turn = turn;
            this.stage = stage;
            this.epoch = epoch;
            this.mono = mono;
            this.received = epoch;
        }

        RawEv phase(String v) { phase = v; return this; }
        RawEv result(String v) { result = v; return this; }
        RawEv reason(String v) { reason = v; return this; }
        RawEv domain(String v) { domain = v; return this; }
        RawEv operationId(String v) { operationId = v; return this; }
        RawEv duration(Long v) { duration = v; return this; }
        RawEv payload(String v) { payload = v; return this; }
        RawEv received(long v) { received = v; return this; }
        RawEv session(String v) { session = v; return this; }
        RawEv device(String v) { device = v; return this; }
        RawEv model(String v) { model = v; return this; }
        RawEv flavor(String v) { flavor = v; return this; }
        RawEv appVersion(String v) { appVersion = v; return this; }
        RawEv configVersion(String v) { configVersion = v; return this; }
        RawEv emitter(String v) { emitter = v; return this; }
        RawEv spanId(String v) { spanId = v; return this; }

        RawEventRow build() {
            return new RawEventRow(id, uid, turn, session, device, model, flavor, appVersion,
                    configVersion, spanId, parentSpanId, emitter, stage, phase, epoch, mono,
                    duration, level, result, reason, domain, operationId, payload, received);
        }
    }

    static Ev ev(String uid, String turn, String stage, Long epoch, Long mono) {
        return new Ev(uid, turn, stage, epoch, mono);
    }

    /** Fluent builder for a wire-format v2 event. */
    static final class Ev {
        final String uid;
        final String turn;
        final String stage;
        final Long epoch;
        final Long mono;
        String session = SESSION;
        String spanId;
        String parentSpanId;
        String emitter = "client";
        String phase = "point";
        String level = "info";
        String result;
        String reason;
        String domain;
        String operationId;
        Long duration;
        Map<String, Object> payload = Map.of();

        Ev(String uid, String turn, String stage, Long epoch, Long mono) {
            this.uid = uid;
            this.turn = turn;
            this.stage = stage;
            this.epoch = epoch;
            this.mono = mono;
        }

        Ev session(String v) { session = v; return this; }
        Ev spanId(String v) { spanId = v; return this; }
        Ev parentSpanId(String v) { parentSpanId = v; return this; }
        Ev emitter(String v) { emitter = v; return this; }
        Ev phase(String v) { phase = v; return this; }
        Ev level(String v) { level = v; return this; }
        Ev result(String v) { result = v; return this; }
        Ev reason(String v) { reason = v; return this; }
        Ev domain(String v) { domain = v; return this; }
        Ev operationId(String v) { operationId = v; return this; }
        Ev duration(Long v) { duration = v; return this; }
        Ev payload(Map<String, Object> v) { payload = v; return this; }

        TelemetryEventV2 build() {
            return new TelemetryEventV2(uid, turn, session, spanId, parentSpanId, emitter, stage,
                    phase, epoch, mono, duration, level, result, reason, domain, operationId, payload);
        }
    }

    static TelemetryEnvelopeV2 envelope(TelemetryEventV2... events) {
        return new TelemetryEnvelopeV2(2, DEVICE, MODEL, FLAVOR, APP_VERSION, CONFIG, "wifi",
                null, List.of(events));
    }

    static TelemetryEnvelopeV2 envelopeWithHealth(TelemetryEnvelopeV2.ClientHealth health,
                                                  TelemetryEventV2... events) {
        return new TelemetryEnvelopeV2(2, DEVICE, MODEL, FLAVOR, APP_VERSION, CONFIG, "wifi",
                health, List.of(events));
    }

    static TelemetryEnvelopeV2 envelopeFor(String device, String flavor, String appVersion,
                                           TelemetryEnvelopeV2.ClientHealth health,
                                           TelemetryEventV2... events) {
        return new TelemetryEnvelopeV2(2, device, MODEL, flavor, appVersion, CONFIG, "wifi",
                health, List.of(events));
    }

    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    static byte[] gzip(byte[] input) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(input);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- independent read-only JDBC access to the same SQLite file --------------------

    static List<Map<String, Object>> rows(Path db, String sql, Object... args) {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement pragma = c.createStatement()) {
            pragma.execute("PRAGMA busy_timeout=5000");
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int col = 1; col <= md.getColumnCount(); col++) {
                            row.put(md.getColumnLabel(col), rs.getObject(col));
                        }
                        rows.add(row);
                    }
                }
            }
            return rows;
        } catch (Exception e) {
            throw new IllegalStateException("query failed: " + sql, e);
        }
    }

    static long count(Path db, String sql, Object... args) {
        List<Map<String, Object>> rows = rows(db, sql, args);
        if (rows.isEmpty()) return 0L;
        Object value = rows.get(0).values().iterator().next();
        return value == null ? 0L : ((Number) value).longValue();
    }
}
