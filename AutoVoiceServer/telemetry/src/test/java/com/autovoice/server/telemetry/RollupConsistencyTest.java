package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.DEVICE;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.TURN;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.count;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelope;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelopeFor;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.ev;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.map;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.props;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies the Gold (rollup) == Silver (facts) invariant after late events and dimension moves. */
class RollupConsistencyTest {

    private static final List<String> COUNTERS = List.of(
            "total_turns", "abnormal_turns", "fail_arbiter", "fail_execution", "fail_playback",
            "fail_timeout", "route_cloud_won", "route_local_prio", "route_fallback",
            "tts_cache_hit", "tts_cache_miss", "missing_end", "late_event_turns",
            "bad_payload_turns", "ttfr_sum_ms", "ttfr_valid_count", "ttfa_sum_ms",
            "ttfa_valid_count");

    private static final String EXPECTED_AGGREGATES = """
            SELECT bucket_5m, device_id, app_flavor, app_version, entry_type, domain,
                COUNT(*) AS total_turns,
                SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END) AS abnormal_turns,
                SUM(CASE WHEN primary_failure = 'arbiter' THEN 1 ELSE 0 END) AS fail_arbiter,
                SUM(CASE WHEN primary_failure = 'execution' THEN 1 ELSE 0 END) AS fail_execution,
                SUM(CASE WHEN primary_failure = 'playback' THEN 1 ELSE 0 END) AS fail_playback,
                SUM(CASE WHEN primary_failure = 'timeout' THEN 1 ELSE 0 END) AS fail_timeout,
                SUM(CASE WHEN final_route = 'cloud_won' THEN 1 ELSE 0 END) AS route_cloud_won,
                SUM(CASE WHEN final_route = 'local_priority' THEN 1 ELSE 0 END) AS route_local_prio,
                SUM(CASE WHEN final_route IN ('local_fallback_timeout','local_fallback_offline')
                         THEN 1 ELSE 0 END) AS route_fallback,
                SUM(CASE WHEN tts_cache_state = 'hit' THEN 1 ELSE 0 END) AS tts_cache_hit,
                SUM(CASE WHEN tts_cache_state = 'miss' THEN 1 ELSE 0 END) AS tts_cache_miss,
                SUM(CASE WHEN end_epoch_ms IS NULL THEN 1 ELSE 0 END) AS missing_end,
                SUM(CASE WHEN has_late_event <> 0 THEN 1 ELSE 0 END) AS late_event_turns,
                SUM(CASE WHEN has_bad_payload <> 0 THEN 1 ELSE 0 END) AS bad_payload_turns,
                COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfr_ms IS NOT NULL
                                  THEN ttfr_ms ELSE 0 END), 0) AS ttfr_sum_ms,
                COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfr_ms IS NOT NULL
                                  THEN 1 ELSE 0 END), 0) AS ttfr_valid_count,
                COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfa_ms IS NOT NULL
                                  THEN ttfa_ms ELSE 0 END), 0) AS ttfa_sum_ms,
                COALESCE(SUM(CASE WHEN latency_state <> 'invalid' AND ttfa_ms IS NOT NULL
                                  THEN 1 ELSE 0 END), 0) AS ttfa_valid_count
            FROM v2_turn_facts
            GROUP BY bucket_5m, device_id, app_flavor, app_version, entry_type, domain
            """;

    static String keyOf(Map<String, Object> row) {
        return row.get("bucket_5m") + "|" + row.get("device_id") + "|" + row.get("app_flavor")
                + "|" + row.get("app_version") + "|" + row.get("entry_type") + "|" + row.get("domain");
    }

    static Map<String, Map<String, Long>> counters(Path db, String sql) {
        Map<String, Map<String, Long>> result = new TreeMap<>();
        for (Map<String, Object> row : rows(db, sql)) {
            Map<String, Long> values = new TreeMap<>();
            for (String counter : COUNTERS) {
                Object value = row.get(counter);
                values.put(counter, value == null ? 0L : ((Number) value).longValue());
            }
            result.put(keyOf(row), values);
        }
        return result;
    }

    /** Rollup table must equal a fresh GROUP BY over turn facts, bucket by bucket, counter by counter. */
    static void assertRollupsMatchFacts(Path db) {
        Map<String, Map<String, Long>> actual =
                counters(db, "SELECT * FROM v2_metric_rollups_5m");
        Map<String, Map<String, Long>> expected = counters(db, EXPECTED_AGGREGATES);
        assertEquals(expected, actual, "rollups must equal facts grouped by key");

        long facts = count(db, "SELECT COUNT(*) FROM v2_turn_facts");
        long rollupTotal = actual.values().stream().mapToLong(m -> m.get("total_turns")).sum();
        assertEquals(facts, rollupTotal, "SUM(rollups.total_turns) must equal COUNT(facts)");
        long rollupAbnormal = actual.values().stream().mapToLong(m -> m.get("abnormal_turns")).sum();
        long factsAbnormal = count(db,
                "SELECT COUNT(*) FROM v2_turn_facts WHERE primary_failure <> 'none'");
        assertEquals(factsAbnormal, rollupAbnormal);
        long rollupTtfr = actual.values().stream().mapToLong(m -> m.get("ttfr_valid_count")).sum();
        long factsTtfr = count(db, "SELECT COUNT(*) FROM v2_turn_facts"
                + " WHERE latency_state <> 'invalid' AND ttfr_ms IS NOT NULL");
        assertEquals(factsTtfr, rollupTtfr);
    }

    @Test
    void lateEventUpdatesTheSameFactAndRollupRowStaysExact(@TempDir Path tempDir) {
        Path db = tempDir.resolve("telemetry.db");
        AtomicLong clock = new AtomicLong(1_000_000L);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            assertTrue(pipeline.submit(envelope(
                    ev("l1", TURN, "utterance_start", 1000L, 1000L)
                            .payload(map("entryType", "wake")).build(),
                    ev("l2", TURN, "vad_end", 1100L, 2000L).build(),
                    ev("l3", TURN, "tts_play_start", 1200L, 2500L).build(),
                    ev("l4", TURN, "tts_play_end", 1300L, 3000L).result("completed")
                            .payload(map("event", "completed")).build())));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> before = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals(1L, ((Number) before.get("revision")).longValue());
            assertEquals("completed", before.get("playback_state"));
            assertEquals("none", before.get("primary_failure"));
            assertEquals(500L, ((Number) before.get("ttfr_ms")).longValue());
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"
                    + " WHERE total_turns = 1 AND abnormal_turns = 0 AND late_event_turns = 0"));
            assertRollupsMatchFacts(db);

            // 1.2 s later a conflicting late tts_play_end(failed) arrives for the same turn.
            clock.addAndGet(1200L);
            assertTrue(pipeline.submit(envelope(ev("l5", TURN, "tts_play_end", 4500L, 4500L)
                    .result("failed").payload(map("event", "failed")).build())));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> after = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals(2L, ((Number) after.get("revision")).longValue());
            assertEquals(1_000_000L, ((Number) after.get("created_ms")).longValue());
            assertEquals(1_001_200L, ((Number) after.get("updated_ms")).longValue());
            assertEquals("failed", after.get("playback_state"));
            assertEquals("playback", after.get("primary_failure"));
            assertEquals(1L, ((Number) after.get("has_late_event")).longValue());
            assertEquals(1L, ((Number) after.get("has_conflict")).longValue());
            assertEquals(5L, count(db, "SELECT COUNT(*) FROM v2_raw_events WHERE turn_id = ?", TURN));

            Map<String, Object> rollup = rows(db,
                    "SELECT * FROM v2_metric_rollups_5m WHERE bucket_5m = 0").get(0);
            assertEquals(1L, ((Number) rollup.get("total_turns")).longValue());
            assertEquals(1L, ((Number) rollup.get("abnormal_turns")).longValue());
            assertEquals(1L, ((Number) rollup.get("fail_playback")).longValue());
            assertEquals(1L, ((Number) rollup.get("late_event_turns")).longValue());
            assertEquals(1L, ((Number) rollup.get("missing_end")).longValue());
            assertEquals(500L, ((Number) rollup.get("ttfr_sum_ms")).longValue());
            assertEquals(1L, ((Number) rollup.get("ttfr_valid_count")).longValue());
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"));
            assertRollupsMatchFacts(db);
        }
    }

    @Test
    void lateEventThatChangesDimensionsMovesTheRollupContribution(@TempDir Path tempDir) {
        Path db = tempDir.resolve("dimensions.db");
        AtomicLong clock = new AtomicLong(5_000_000L);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            TelemetryEventV2[] first = {
                    ev("d1", TURN, "utterance_start", 1000L, 100L).domain("vehicle")
                            .payload(map("entryType", "wake")).build(),
                    ev("d2", TURN, "vad_end", 1100L, 200L).domain("vehicle").build(),
                    ev("d3", TURN, "execute", 1200L, 300L).result("applied").domain("vehicle").build(),
                    ev("d4", TURN, "tts_play_start", 1300L, 400L).domain("vehicle").build(),
                    ev("d5", TURN, "turn_finished", 2000L, 500L).domain("vehicle")
                            .payload(map("entryType", "wake")).build()
            };
            assertTrue(pipeline.submit(envelopeFor(DEVICE, "open", "1.0", null, first)));
            assertTrue(pipeline.awaitIdle(10_000));
            Map<String, Object> before = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals("open", before.get("app_flavor"));
            assertEquals("1.0", before.get("app_version"));
            assertEquals("vehicle", before.get("domain"));
            assertEquals("applied", before.get("execution_state"));

            // A late event arrives under a new envelope flavor/version and explicit domain.
            clock.addAndGet(2000L);
            TelemetryEventV2 late = ev("d6", TURN, "execute", 3000L, 350L)
                    .result("failed").domain("navigation").build();
            assertTrue(pipeline.submit(envelopeFor(DEVICE, "iflytek", "2.0", null, late)));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> after = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals(2L, ((Number) after.get("revision")).longValue());
            assertEquals("iflytek", after.get("app_flavor"));
            assertEquals("2.0", after.get("app_version"));
            assertEquals("navigation", after.get("domain"));
            assertEquals("failed", after.get("execution_state"));
            assertEquals("execution", after.get("primary_failure"));

            assertEquals(0L, count(db,
                    "SELECT COUNT(*) FROM v2_metric_rollups_5m WHERE app_flavor = 'open'"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"));
            Map<String, Object> rollup = rows(db, """
                    SELECT * FROM v2_metric_rollups_5m
                    WHERE app_flavor = 'iflytek' AND app_version = '2.0' AND domain = 'navigation'
                    """).get(0);
            assertEquals(1L, ((Number) rollup.get("total_turns")).longValue());
            assertEquals(1L, ((Number) rollup.get("abnormal_turns")).longValue());
            assertEquals(1L, ((Number) rollup.get("fail_execution")).longValue());
            assertRollupsMatchFacts(db);
        }
    }

    @Test
    void rollupsAcrossManyTurnsBucketsFlavorsAndFailuresMatchFacts(@TempDir Path tempDir) {
        Path db = tempDir.resolve("many.db");
        AtomicLong clock = new AtomicLong(5_000_000L);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            for (int i = 0; i < 9; i++) {
                String turnId = "turn-" + i;
                long base = 300_000L * (i % 3) + 10_000L;
                boolean text = i % 2 == 1;
                boolean wake = !text;
                String flavor = i % 2 == 0 ? "open" : "iflytek";
                String version = i < 5 ? "1.0" : "2.0";
                String domain = switch (i % 3) {
                    case 0 -> "vehicle";
                    case 1 -> "navigation";
                    default -> "skill";
                };
                String entry = text ? "text" : (i % 4 == 0 ? "wake" : "button");
                long anchor = text ? base : base + 50L;
                TelemetryEventV2[] events = {
                        ev("u" + i, turnId, "utterance_start", base, base).domain(domain)
                                .payload(map("entryType", entry)).build(),
                        ev("v" + i, turnId, "vad_end", base + 20, base + 50L).domain(domain).build(),
                        ev("e" + i, turnId, "execute", base + 100, anchor + 100L).domain(domain)
                                .result(i % 3 == 0 ? "failed" : "applied").build(),
                        ev("s" + i, turnId, "tts_play_start", base + 150, anchor + 200L)
                                .domain(domain).build(),
                        ev("p" + i, turnId, "tts_play_end", base + 200, anchor + 300L)
                                .domain(domain).result(i % 4 == 3 ? "failed" : "completed")
                                .payload(map("event", i % 4 == 3 ? "failed" : "completed")).build(),
                        ev("f" + i, turnId, "turn_finished", base + 250, anchor + 350L)
                                .domain(domain).result("completed").build()
                };
                assertTrue(pipeline.submit(envelopeFor("dev-" + (i % 2), flavor, version, null, events)));
            }
            assertTrue(pipeline.awaitIdle(15_000));

            assertEquals(9L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            assertEquals(9L, count(db, "SELECT SUM(total_turns) FROM v2_metric_rollups_5m"));
            assertEquals(3L, count(db,
                    "SELECT COUNT(*) FROM (SELECT 1 FROM v2_metric_rollups_5m GROUP BY bucket_5m)"));
            assertTrue(count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"
                    + " WHERE total_turns <> 1") == 0L, "every fact key is unique in this fixture");
            assertRollupsMatchFacts(db);
        }
    }
}
