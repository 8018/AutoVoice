package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Client/server completeness counter parity: a turn carries an inclusive positive
 * device_seq range; heartbeats, late events and navigation-only envelopes carry (0,0)
 * and therefore must never add a received-turn unit.
 */
class TelemetryV2HealthParityTest {

    @TempDir
    Path tmp;

    @Test
    void zeroSequenceEnvelopesOnlyContributeDroppedCountersNotSeqDelta() throws Exception {
        TelemetryProperties props = new TelemetryProperties(true, tmp.resolve("health.db").toString(),
                tmp.resolve("audio").toString(), 7, "", "", false, 1L << 20, "", true);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props)) {
            TelemetryEventV2 turnEvent = new TelemetryEventV2("e1", "t1", "s1", null, null,
                    "client", "vad", "end", 1_000L, 500L, null, "info", null, null,
                    "vehicle", null, Map.of("bytes", 320));
            TelemetryEnvelopeV2 turn = new TelemetryEnvelopeV2(2, "d1", "Xiaomi 14", "open",
                    "1.5.0", "cfg", "wifi", new TelemetryEnvelopeV2.ClientHealth(1L, 1L, 0L, 0L, 0L),
                    List.of(turnEvent));
            assertTrue(pipeline.submit(turn));
            assertTrue(pipeline.awaitIdle(5_000));

            TelemetryEventV2 lateEvent = new TelemetryEventV2("e2", null, "s1", null, null,
                    "client", "navigation_handshake", "point", 1_100L, null, null, "info",
                    null, null, "navigation", null, Map.of("protocol", "legacy"));
            TelemetryEnvelopeV2 nonTurn = new TelemetryEnvelopeV2(2, "d1", "Xiaomi 14", "open",
                    "1.5.0", "cfg", "wifi", new TelemetryEnvelopeV2.ClientHealth(0L, 0L, 2L, 1L, 0L),
                    List.of(lateEvent));
            assertTrue(pipeline.submit(nonTurn));
            assertTrue(pipeline.awaitIdle(5_000));

            TelemetryEnvelopeV2 heartbeat = new TelemetryEnvelopeV2(2, "d1", "Xiaomi 14", "open",
                    "1.5.0", "cfg", "wifi", new TelemetryEnvelopeV2.ClientHealth(0L, 0L, 0L, 0L, 3L),
                    List.of());
            assertTrue(pipeline.submit(heartbeat));
            assertTrue(pipeline.awaitIdle(5_000));

            try (var c = DriverManager.getConnection("jdbc:sqlite:" + props.dbPath());
                 var st = c.createStatement();
                 var rs = st.executeQuery("SELECT SUM(seq_delta), SUM(dropped_json), "
                         + "SUM(dropped_audio) FROM v2_device_ingest_health")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1), "one real turn, not heartbeat/late envelopes");
                assertEquals(2L, rs.getLong(2));
                assertEquals(1L, rs.getLong(3));
            }
        }
    }
}
