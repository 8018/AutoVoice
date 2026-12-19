package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.DEVICE;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.SESSION;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.TURN;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.count;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelope;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelopeFor;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelopeWithHealth;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.ev;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.gzip;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.map;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.props;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchIngestPipelineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /** Small deterministic wake turn: ttfr=100 (anchor+200 - anchor-100), ttfa=200. */
    private static TelemetryEventV2[] simpleTurn(String turnId, long epoch, long monoAnchor) {
        return new TelemetryEventV2[]{
                ev(turnId + ":u1", turnId, "utterance_start", epoch, monoAnchor)
                        .payload(map("entryType", "wake")).build(),
                ev(turnId + ":u2", turnId, "vad_end", epoch + 10, monoAnchor + 100).build(),
                ev(turnId + ":u3", turnId, "execute", epoch + 20, monoAnchor + 200)
                        .result("applied").domain("vehicle").build(),
                ev(turnId + ":u4", turnId, "tts_play_start", epoch + 30, monoAnchor + 300)
                        .domain("vehicle").build(),
                ev(turnId + ":u5", turnId, "turn_finished", epoch + 40, monoAnchor + 400)
                        .domain("vehicle").payload(map("entryType", "wake")).build()
        };
    }

    private static long num(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value == null ? 0L : ((Number) value).longValue();
    }

    @Test
    void ingestPersistsRawFactRollupsSessionsHealthAndNavigationOperations(@TempDir Path tempDir)
            throws Exception {
        Path db = tempDir.resolve("telemetry.db");
        AtomicLong clock = new AtomicLong(1_000_000L);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            TelemetryEnvelopeV2.ClientHealth health =
                    new TelemetryEnvelopeV2.ClientHealth(10L, 12L, 2L, 1L, 0L);
            TelemetryEnvelopeV2 envelope = envelopeWithHealth(health,
                    ev("e1", TURN, "utterance_start", 1000L, 1000L)
                            .payload(map("entryType", "wake")).build(),
                    ev("e2", TURN, "vad_end", 1100L, 2000L).build(),
                    ev("e3", TURN, "execute", 1200L, 2420L).result("applied")
                            .operationId("climate.set")
                            .payload(map("intent", "navigation/plan")).build(),
                    ev("e4", TURN, "tts_play_start", 1300L, 2590L).build(),
                    ev("e5", TURN, "tts_play_end", 1400L, 3000L).result("completed")
                            .payload(map("event", "completed")).build(),
                    ev("e6", TURN, "navigation_operation", 1410L, 3000L).domain("navigation")
                            .payload(map("operation", "plan", "result", "succeeded",
                                    "durationMs", 210, "operationUid", "op-1",
                                    "finishedEpochMs", 1400L)).build(),
                    // System navigation operation without turn: must not create a turn fact.
                    ev("nav-auto-1", null, "navigation_operation", 1500L, null)
                            .operationId("start")
                            .payload(map("result", "failed")).build(),
                    // Explicit v2 turn id is preserved on the operation, but the orphan turn
                    // still has no reducible event, so no turn fact may be created.
                    ev("nav-orphan-1", "orphan-turn", "navigation_operation", 1600L, null)
                            .payload(map("operation", "trip_request", "result", "accepted",
                                    "durationMs", 50, "finishedEpochMs", 1550L)).build());

            assertTrue(pipeline.submit(envelope));
            assertTrue(pipeline.awaitIdle(10_000));

            assertEquals(8L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            assertEquals(0L, count(db,
                    "SELECT COUNT(*) FROM v2_turn_facts WHERE turn_id = 'orphan-turn'"));

            Map<String, Object> fact = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals("wake", fact.get("entry_type"));
            assertEquals("navigation", fact.get("domain"));
            assertEquals("climate.set", fact.get("operation_id"));
            assertEquals("open", fact.get("app_flavor"));
            assertEquals("Xiaomi 14", fact.get("device_model"));
            assertEquals("1.5.0", fact.get("app_version"));
            assertEquals("cfg-1", fact.get("config_version"));
            assertEquals("applied", fact.get("execution_state"));
            assertEquals("completed", fact.get("playback_state"));
            assertEquals("none", fact.get("primary_failure"));
            assertEquals(420L, num(fact, "ttfr_ms"));
            assertEquals(590L, num(fact, "ttfa_ms"));
            assertEquals("valid", fact.get("latency_state"));
            assertEquals(1L, num(fact, "revision"));
            assertEquals(1_000_000L, num(fact, "created_ms"));
            assertEquals(1_000_000L, num(fact, "updated_ms"));
            assertEquals(1000L, num(fact, "start_epoch_ms"));
            assertNull(fact.get("end_epoch_ms"));

            Map<String, Object> rollup = rows(db, "SELECT * FROM v2_metric_rollups_5m").get(0);
            assertEquals(0L, num(rollup, "bucket_5m"));
            assertEquals(1L, num(rollup, "total_turns"));
            assertEquals(0L, num(rollup, "abnormal_turns"));
            assertEquals(1L, num(rollup, "ttfr_valid_count"));
            assertEquals(420L, num(rollup, "ttfr_sum_ms"));
            assertEquals(1L, num(rollup, "ttfa_valid_count"));
            assertEquals(590L, num(rollup, "ttfa_sum_ms"));
            assertEquals(1L, num(rollup, "missing_end"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);

            List<Map<String, Object>> operations = rows(db,
                    "SELECT * FROM v2_domain_operations ORDER BY operation_uid");
            assertEquals(3, operations.size());
            Map<String, Object> op1 = operations.stream()
                    .filter(o -> "op-1".equals(o.get("operation_uid"))).findFirst().orElseThrow();
            assertEquals(TURN, op1.get("turn_id"));
            assertEquals(DEVICE, op1.get("device_id"));
            assertEquals("open", op1.get("app_flavor"));
            assertEquals("1.5.0", op1.get("app_version"));
            assertEquals("navigation", op1.get("domain"));
            assertEquals("plan", op1.get("operation_name"));
            assertEquals("succeeded", op1.get("outcome"));
            assertEquals(210L, num(op1, "duration_ms"));
            assertEquals(1400L, num(op1, "finished_epoch_ms"));
            assertEquals(1_000_000L, num(op1, "created_ms"));

            Map<String, Object> navAuto = operations.stream()
                    .filter(o -> "nav-auto-1".equals(o.get("operation_uid"))).findFirst().orElseThrow();
            assertNull(navAuto.get("turn_id"));
            assertEquals("start", navAuto.get("operation_name"));
            assertEquals("failed", navAuto.get("outcome"));
            assertNull(navAuto.get("duration_ms"));
            assertEquals(1500L, num(navAuto, "finished_epoch_ms"));

            Map<String, Object> navOrphan = operations.stream()
                    .filter(o -> "nav-orphan-1".equals(o.get("operation_uid"))).findFirst().orElseThrow();
            assertEquals("orphan-turn", navOrphan.get("turn_id"));
            assertEquals("trip_request", navOrphan.get("operation_name"));
            assertEquals("accepted", navOrphan.get("outcome"));
            assertEquals(50L, num(navOrphan, "duration_ms"));
            assertEquals(1550L, num(navOrphan, "finished_epoch_ms"));

            Map<String, Object> session = rows(db,
                    "SELECT * FROM v2_sessions WHERE session_id = ?", SESSION).get(0);
            assertEquals(DEVICE, session.get("device_id"));
            assertEquals("Xiaomi 14", session.get("device_model"));
            assertEquals("open", session.get("app_flavor"));
            assertEquals("1.5.0", session.get("app_version"));
            assertEquals("cfg-1", session.get("config_version"));
            assertEquals("wifi", session.get("network_type"));
            assertEquals(1_000_000L, num(session, "connected_ms"));
            assertEquals(1_000_000L, num(session, "last_active_ms"));
            assertEquals(0L, num(session, "reconnect_count"));

            Map<String, Object> healthRow = rows(db,
                    "SELECT * FROM v2_device_ingest_health").get(0);
            assertEquals(DEVICE, healthRow.get("device_id"));
            assertEquals("open", healthRow.get("app_flavor"));
            assertEquals(900_000L, num(healthRow, "bucket_5m"));
            assertEquals(3L, num(healthRow, "seq_delta"));
            assertEquals(2L, num(healthRow, "dropped_json"));
            assertEquals(1L, num(healthRow, "dropped_audio"));
            assertEquals(1_000_000L, num(healthRow, "received_ms"));
        }
    }

    @Test
    void duplicateEnvelopeReplayIsIdempotentAndOnlyNewEventsAdvanceRevision(@TempDir Path tempDir) {
        Path db = tempDir.resolve("dup.db");
        AtomicLong clock = new AtomicLong(2_000_000L);
        TelemetryEnvelopeV2.ClientHealth health =
                new TelemetryEnvelopeV2.ClientHealth(1L, 2L, 0L, 0L, 0L);
        TelemetryEnvelopeV2 first = envelopeWithHealth(health,
                ev("dup-1", TURN, "utterance_start", 2_000L, 2_000L)
                        .payload(map("entryType", "wake")).build(),
                ev("dup-2", TURN, "vad_end", 2_100L, 2_100L).build());

        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            assertTrue(pipeline.submit(first));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> beforeFact = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            Map<String, Object> beforeRollup = rows(db,
                    "SELECT * FROM v2_metric_rollups_5m").get(0);
            assertEquals(1L, num(beforeFact, "revision"));
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_device_ingest_health"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);

            // Exact same envelope (same event_uid + same clientHealth) replayed twice more.
            assertTrue(pipeline.submit(first));
            assertTrue(pipeline.submit(first));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> replayedFact = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals(1L, num(replayedFact, "revision"));
            assertEquals(beforeFact.get("updated_ms"), replayedFact.get("updated_ms"));
            assertEquals(beforeFact, replayedFact);
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_device_ingest_health"),
                    "a fully duplicated replay must not inflate completeness again");
            assertEquals(beforeRollup, rows(db, "SELECT * FROM v2_metric_rollups_5m").get(0));
            RollupConsistencyTest.assertRollupsMatchFacts(db);

            // One genuinely new event plus one duplicate: exactly one row is added and the
            // fact revision increments once.
            clock.addAndGet(5_000L);
            TelemetryEnvelopeV2 mixed = envelopeWithHealth(
                    new TelemetryEnvelopeV2.ClientHealth(3L, 3L, 0L, 0L, 0L),
                    ev("dup-2", TURN, "vad_end", 2_100L, 2_100L).build(),
                    ev("dup-3", TURN, "turn_finished", 2_300L, 2_300L)
                            .payload(map("entryType", "wake")).build());
            assertTrue(pipeline.submit(mixed));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> updatedFact = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals(2L, num(updatedFact, "revision"));
            assertEquals(2_300L, num(updatedFact, "end_epoch_ms"));
            assertEquals(3L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_device_ingest_health"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"));
            assertEquals(1L, count(db,
                    "SELECT SUM(total_turns) FROM v2_metric_rollups_5m"));
            assertEquals(0L, count(db,
                    "SELECT missing_end FROM v2_metric_rollups_5m LIMIT 1"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);
        }
    }

    @Test
    void sensitiveKeysAreBlockedRecursivelyAndL2TranscriptKeysAreRedacted(@TempDir Path tempDir)
            throws Exception {
        Path db = tempDir.resolve("redact.db");
        AtomicLong clock = new AtomicLong(3_000_000L);
        Map<String, Object> asrPayload = map(
                "text", "打开车窗",
                "credentials", map(
                        "apiKey", "sk-credential",
                        "nested", map("authorization_token", "Bearer credential-nested",
                                "note", "visible-note")),
                "nested", map(
                        "transcript", "inner transcript",
                        "apiKey", "sk-secret",
                        "authorization_token", "Bearer abc",
                        "safe", "value",
                        "list", List.of(map("password", "p@ss"),
                                map("label", "ok"),
                                map("llmText", "llm answer"))));
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            assertTrue(pipeline.submit(envelope(
                    ev("r1", TURN, "utterance_start", 1000L, 1000L)
                            .payload(map("entryType", "wake")).build(),
                    ev("r2", TURN, "cloud_asr", 1100L, null).payload(asrPayload).build())));
            assertTrue(pipeline.awaitIdle(10_000));

            String payloadJson = rows(db,
                    "SELECT payload_json FROM v2_raw_events WHERE event_uid = 'r2'").get(0)
                    .get("payload_json").toString();
            assertFalse(payloadJson.contains("打开车窗"));
            assertFalse(payloadJson.contains("sk-secret"));
            assertFalse(payloadJson.contains("Bearer abc"));
            assertFalse(payloadJson.contains("p@ss"));
            assertFalse(payloadJson.contains("llm answer"));
            assertFalse(payloadJson.contains("sk-credential"));
            assertFalse(payloadJson.contains("Bearer credential-nested"));
            Map<String, Object> payload = MAPPER.readValue(payloadJson, MAP_TYPE);
            assertEquals("[redacted]", payload.get("text"));
            @SuppressWarnings("unchecked")
            Map<String, Object> credentials = (Map<String, Object>) payload.get("credentials");
            assertEquals("[blocked]", credentials.get("apiKey"));
            @SuppressWarnings("unchecked")
            Map<String, Object> credentialNested = (Map<String, Object>) credentials.get("nested");
            assertEquals("[blocked]", credentialNested.get("authorization_token"));
            assertEquals("visible-note", credentialNested.get("note"));
            @SuppressWarnings("unchecked")
            Map<String, Object> nested = (Map<String, Object>) payload.get("nested");
            assertEquals("[redacted]", nested.get("transcript"));
            assertEquals("[blocked]", nested.get("apiKey"));
            assertEquals("[blocked]", nested.get("authorization_token"));
            assertEquals("value", nested.get("safe"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = (List<Map<String, Object>>) nested.get("list");
            assertEquals("[blocked]", list.get(0).get("password"));
            assertEquals("ok", list.get(1).get("label"));
            assertEquals("[redacted]", list.get(2).get("llmText"));
            assertNull(rows(db, "SELECT asr_cloud FROM v2_turn_facts WHERE turn_id = ?", TURN)
                    .get(0).get("asr_cloud"));

            // With capture enabled L2 text is kept, while sensitive keys stay blocked.
            Map<String, Object> captured = BatchIngestPipeline.sanitizePayload(asrPayload, true);
            assertEquals("打开车窗", captured.get("text"));
            @SuppressWarnings("unchecked")
            Map<String, Object> capturedNested = (Map<String, Object>) captured.get("nested");
            assertEquals("inner transcript", capturedNested.get("transcript"));
            assertEquals("[blocked]", capturedNested.get("apiKey"));
        }

        // End-to-end capture-enabled pipeline persists the transcript in the fact.
        Path captureDb = tempDir.resolve("capture.db");
        assertTrue(props(captureDb, true).transcriptCaptureEnabled());
        try (BatchIngestPipeline pipeline =
                     new BatchIngestPipeline(props(captureDb, true), () -> 3_000_000L)) {
            assertTrue(pipeline.submit(envelope(
                    ev("c1", TURN, "utterance_start", 1000L, 1000L)
                            .payload(map("entryType", "wake")).build(),
                    ev("c2", TURN, "vad_end", 1100L, 2000L).build(),
                    ev("c3", TURN, "cloud_asr", 1200L, null)
                            .payload(map("text", "打开车窗", "apiKey", "sk-secret")).build())));
            assertTrue(pipeline.awaitIdle(10_000));
            Map<String, Object> fact = rows(captureDb,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals("打开车窗", fact.get("asr_cloud"));
            String rawPayload = rows(captureDb,
                    "SELECT payload_json FROM v2_raw_events WHERE event_uid = 'c3'").get(0)
                    .get("payload_json").toString();
            assertTrue(rawPayload.contains("[blocked]"));
            assertFalse(rawPayload.contains("sk-secret"));
        }
    }

    @Test
    void audioPathPendingAndLateUpdateAuditAndLivePublisherAfterCommit(@TempDir Path tempDir) {
        Path db = tempDir.resolve("audio.db");
        AtomicLong clock = new AtomicLong(1_000_000L);
        List<String> published = Collections.synchronizedList(new ArrayList<>());
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            pipeline.setLivePublisher(turnIds -> {
                for (String turnId : turnIds) {
                    // The fact must already be readable (i.e. publish happens after commit).
                    long visible = count(db,
                            "SELECT COUNT(*) FROM v2_turn_facts WHERE turn_id = ?", turnId);
                    published.add(turnId + ":" + visible);
                }
            });

            // Audio upload arrives before the /round events: remember it as pending.
            pipeline.setAudioPath(TURN, "/audio/first.wav");
            assertTrue(pipeline.submit(envelope(simpleTurn(TURN, 1000L, 1000L))));
            assertTrue(pipeline.awaitIdle(10_000));

            Map<String, Object> fact = rows(db,
                    "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals("/audio/first.wav", fact.get("audio_path"));
            assertEquals(1L, num(fact, "revision"), "pending audio is applied on materialization");
            assertEquals(List.of(TURN + ":1"), published);

            clock.addAndGet(1000L);
            pipeline.setAudioPath(TURN, "/audio/second.wav");
            assertTrue(pipeline.awaitIdle(10_000));
            fact = rows(db, "SELECT * FROM v2_turn_facts WHERE turn_id = ?", TURN).get(0);
            assertEquals("/audio/second.wav", fact.get("audio_path"));
            assertEquals(2L, num(fact, "revision"));
            assertEquals(1_001_000L, num(fact, "updated_ms"));
            assertEquals(List.of(TURN + ":1", TURN + ":1"), published);

            // setAudioPath for a turn that never materializes is a no-op.
            pipeline.setAudioPath("never-seen-turn", "/audio/x.wav");
            pipeline.auditAudio("READ_AUDIO", DEVICE, TURN, "admin", "127.0.0.1");
            assertTrue(pipeline.awaitIdle(10_000));
            assertEquals(0L, count(db,
                    "SELECT COUNT(*) FROM v2_turn_facts WHERE turn_id = 'never-seen-turn'"));
            Map<String, Object> audit = rows(db, "SELECT * FROM v2_audio_audit_log").get(0);
            assertEquals("READ_AUDIO", audit.get("action"));
            assertEquals(DEVICE, audit.get("target_device_id"));
            assertEquals(TURN, audit.get("target_turn_id"));
            assertEquals("admin", audit.get("actor_role"));
            assertEquals("127.0.0.1", audit.get("remote_addr"));
            assertEquals(1_001_000L, num(audit, "ts_ms"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);
        }
    }

    @Test
    void retentionCleanupRemovesOldRowsAndKeepsRollupsConsistent(@TempDir Path tempDir) {
        Path db = tempDir.resolve("retention.db");
        AtomicLong clock = new AtomicLong(1_000_000L);
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false), clock::get)) {
            assertTrue(pipeline.submit(envelopeFor("dev-old", "open", "1.0", null,
                    simpleTurn("old-turn", 1_000_000L, 1000L))));
            assertTrue(pipeline.awaitIdle(10_000));

            clock.set(10_000_000L);
            assertTrue(pipeline.submit(envelopeFor("dev-new", "iflytek", "2.0", null,
                    simpleTurn("new-turn", 10_000_000L, 1000L))));
            assertTrue(pipeline.awaitIdle(10_000));
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            assertEquals(2L, count(db, "SELECT SUM(total_turns) FROM v2_metric_rollups_5m"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);

            pipeline.cleanupOlderThan(5_000_000L);
            assertTrue(pipeline.awaitIdle(10_000));

            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            assertEquals(1L, count(db,
                    "SELECT COUNT(*) FROM v2_turn_facts WHERE turn_id = 'new-turn'"));
            assertEquals(0L, count(db,
                    "SELECT COUNT(*) FROM v2_raw_events WHERE turn_id = 'old-turn'"));
            assertEquals(5L, count(db,
                    "SELECT COUNT(*) FROM v2_raw_events WHERE turn_id = 'new-turn'"));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_metric_rollups_5m"));
            assertEquals(1L, count(db, "SELECT SUM(total_turns) FROM v2_metric_rollups_5m"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);

            // Cleanup must not disturb further ingest.
            assertTrue(pipeline.submit(envelope(simpleTurn("late-new-turn", 10_000_100L, 5000L))));
            assertTrue(pipeline.awaitIdle(10_000));
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            RollupConsistencyTest.assertRollupsMatchFacts(db);
        }
    }

    @Test
    void submitValidationRejectsInvalidEnvelopesAndClosedPipelineReturnsFalse(@TempDir Path tempDir) {
        Path db = tempDir.resolve("validation.db");
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 4_000_000L)) {
            assertThrows(IllegalArgumentException.class, () -> pipeline.submit(null));
            assertThrows(IllegalArgumentException.class, () -> pipeline.submit(
                    new TelemetryEnvelopeV2(1, DEVICE, "m", "open", "1.0", "cfg", null, List.of())));
            assertThrows(IllegalArgumentException.class, () -> pipeline.submit(
                    new TelemetryEnvelopeV2(2, DEVICE, "m", "open", "1.0", "cfg", null,
                            List.of(ev("bad-1", TURN, "vad", 1L, 1L).build(),
                                    ev("", TURN, "vad", 2L, 2L).build()))));
            assertThrows(IllegalArgumentException.class, () -> pipeline.submit(envelope(
                    ev("bad-2", TURN, "", 1L, 1L).build())));
            assertThrows(IllegalArgumentException.class, () -> pipeline.submit(envelope(
                    ev("bad-3", TURN, "vad", null, 1L).build())));

            TelemetryEventV2[] tooMany = new TelemetryEventV2[513];
            for (int i = 0; i < tooMany.length; i++) {
                tooMany[i] = ev("bulk-" + i, TURN, "vad", 1L + i, 1L + i).build();
            }
            assertThrows(IllegalArgumentException.class,
                    () -> pipeline.submit(envelope(tooMany)));
            // Rejected submissions must not have consumed queue capacity.
            assertEquals(0L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));

            assertTrue(pipeline.submit(envelope(simpleTurn("valid-turn", 1000L, 1000L))));
            assertTrue(pipeline.awaitIdle(10_000));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));

            pipeline.close();
            assertFalse(pipeline.submit(envelope(simpleTurn("after-close", 2000L, 2000L))));
            pipeline.close(); // idempotent
            assertTrue(pipeline.awaitIdle(1_000));
        }
    }
}
