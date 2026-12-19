package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** AC-OBS-1: unified sessionId+recordId identity, per-round seq ordering and legacy fallback. */
class TelemetryIdentityOrderingTest {

    @TempDir
    Path tmp;

    private TelemetryService service(String name) {
        return new TelemetryService(new TelemetryProperties(true, tmp.resolve(name).toString(),
                tmp.resolve("audio").toString(), 7));
    }

    private static TelemetryEvent identified(String stage, long ts, String sessionId, String recordId,
                                             long seq, Map<String, Object> payload) {
        return new TelemetryEvent(stage, ts, "info", payload,
                "", sessionId, "", "", "", "", "", sessionId, recordId, seq);
    }

    @Test
    void deviceEventsOrderBySeqEvenWhenClockTimestampsGoBackwards() {
        try (TelemetryService svc = service("seq.db")) {
            svc.recordDeviceRound(new TelemetryService.DeviceRoundPayload("rec-1", "sess-1", "dev",
                    "button", 5000L, 6000L, List.of(
                    // Deliberately scrambled arrival, timestamps and seq: seq is the causal order.
                    identified("tts_cache_hit", 100L, "sess-1", "rec-1", 2L,
                            Map.of("cache", "hit")),
                    identified("cloud_arbiter", 5000L, "sess-1", "rec-1", 0L,
                            Map.of("route", "cloud")),
                    new TelemetryEvent("legacy_cloud", 3000L, "info", Map.of("text", "old")),
                    identified("tts_play", 4000L, "sess-1", "rec-1", 1L,
                            Map.of("result", "started")),
                    // Identity mirrored in payload only is accepted as a fallback.
                    new TelemetryEvent("execute", 50L, "info",
                            Map.of("sessionId", "sess-1", "recordId", "rec-1", "seq", 3L))
            ), "rec-1"));

            RoundDetail detail = svc.queryRound("rec-1");
            assertEquals(List.of("cloud_arbiter", "tts_play", "tts_cache_hit", "execute", "legacy_cloud"),
                    detail.events().stream().map(TelemetryEvent::stage).toList());
            assertEquals(List.of(0L, 1L, 2L, 3L), detail.events().stream()
                    .limit(4).map(TelemetryEvent::seq).toList());
            assertNull(detail.events().get(4).seq());
            for (TelemetryEvent event : detail.events()) {
                assertEquals("sess-1", event.sessionId(), event.stage());
                assertEquals("rec-1", event.recordId(), event.stage());
            }
            // The aggregate columns still come from payload content, not from identity fields.
            assertEquals("cloud", detail.cloudDecision());
            assertEquals(Boolean.TRUE, detail.summary().ttsCacheHit());
        }
    }

    @Test
    void legacyRoundWithoutIdentityOrSeqFallsBackToUtteranceIdTimestampAndInsertionOrder() {
        try (TelemetryService svc = service("legacy.db")) {
            // Seven-argument legacy constructor: no recordId, no event identities, no seq.
            svc.recordDeviceRound(new TelemetryService.DeviceRoundPayload("utt-old", "sess-old",
                    "dev-old", "button", 1000L, 5000L, List.of(
                    new TelemetryEvent("b", 2000L, "info", Map.of("n", 1)),
                    new TelemetryEvent("a", 1000L, "info", Map.of("n", 2)),
                    new TelemetryEvent("c", 2000L, "info", Map.of("n", 3))
            )));
            RoundDetail detail = svc.queryRound("utt-old");
            assertEquals(List.of("a", "b", "c"),
                    detail.events().stream().map(TelemetryEvent::stage).toList());
            for (TelemetryEvent event : detail.events()) {
                assertEquals("sess-old", event.sessionId());
                assertEquals("utt-old", event.recordId());
                assertNull(event.seq());
            }
            assertEquals(1, detail.events().get(1).payload().get("n"));
        }
    }

    @Test
    void serverSideEventsUseRoundIdentityWithoutInventingSeq() {
        try (TelemetryService svc = service("server.db")) {
            // Server instrumentation can land before the device batch tells us the session.
            svc.record("rec-2", new TelemetryEvent("cloud_arbiter", 1000L, "info",
                    Map.of("route", "cloud")));
            svc.recordDeviceRound(new TelemetryService.DeviceRoundPayload("rec-2", "sess-2", "dev",
                    "button", 0L, 3000L, List.of(
                    identified("tts_play", 2000L, "sess-2", "rec-2", 1L, Map.of("result", "started")),
                    identified("utterance_start", 2500L, "sess-2", "rec-2", 0L, Map.of())
            ), "rec-2"));
            svc.record("rec-2", new TelemetryEvent("llm", 1200L, "info", Map.of("text", "hi")));

            RoundDetail detail = svc.queryRound("rec-2");
            assertEquals(List.of("utterance_start", "tts_play", "cloud_arbiter", "llm"),
                    detail.events().stream().map(TelemetryEvent::stage).toList());
            assertEquals(List.of(0L, 1L), detail.events().stream().limit(2)
                    .map(TelemetryEvent::seq).toList());
            for (TelemetryEvent event : detail.events()) {
                assertEquals("sess-2", event.sessionId(), event.stage());
                assertEquals("rec-2", event.recordId(), event.stage());
            }
            assertNull(detail.events().get(2).seq());
            assertNull(detail.events().get(3).seq());
            assertEquals("cloud", detail.cloudDecision());
        }
    }

    @Test
    void conflictingIdentityAndInvalidSeqAreRejectedBeforeMutation() {
        try (TelemetryService svc = service("conflict.db")) {
            assertThrows(IllegalArgumentException.class, () -> svc.recordDeviceRound(
                    new TelemetryService.DeviceRoundPayload("rec-a", "sess-a", "dev", "button", 1L, 2L,
                            List.of(), "rec-b")));
            assertThrows(IllegalArgumentException.class, () -> svc.recordDeviceRound(
                    new TelemetryService.DeviceRoundPayload("rec-a", "sess-a", "dev", "button", 1L, 2L,
                            List.of(identified("vad", 1L, "other-session", "rec-a", 0L, Map.of())))));
            assertThrows(IllegalArgumentException.class, () -> svc.recordDeviceRound(
                    new TelemetryService.DeviceRoundPayload("rec-a", "sess-a", "dev", "button", 1L, 2L,
                            List.of(identified("vad", 1L, "sess-a", "other-record", 0L, Map.of())))));
            assertThrows(IllegalArgumentException.class, () -> svc.recordDeviceRound(
                    new TelemetryService.DeviceRoundPayload("rec-a", "sess-a", "dev", "button", 1L, 2L,
                            List.of(identified("vad", 1L, "sess-a", "rec-a", -1L, Map.of())))));
            assertThrows(IllegalArgumentException.class, () -> svc.recordDeviceRound(
                    new TelemetryService.DeviceRoundPayload("rec-a", "sess-a", "dev", "button", 1L, 2L,
                            List.of(new TelemetryEvent("vad", 1L, "info",
                                    Map.of("sessionId", "sess-a", "recordId", "rec-a", "seq", 2L),
                                    "", "sess-a", "", "", "", "", "", "sess-a", "rec-a", 1L)))));
            assertNull(svc.queryRound("rec-a"));
            assertNull(svc.queryRound("rec-b"));
            assertNull(svc.queryRound("other-record"));
        }
    }

    @Test
    void openingALegacyDatabaseAddsIdentityColumnsWithoutLosingTimeline() throws Exception {
        Path db = tmp.resolve("old.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE rounds (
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
                    CREATE TABLE events (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      utterance_id TEXT NOT NULL,
                      stage TEXT NOT NULL, ts_ms INTEGER NOT NULL,
                      level TEXT NOT NULL, payload_json TEXT
                    )
                    """);
            st.execute("INSERT INTO rounds (utterance_id, session_id, device_id, source, start_ms, end_ms, created_ms)"
                    + " VALUES ('utt-old', 'sess-old', 'dev', 'button', 1000, 2000, 1500)");
            st.execute("INSERT INTO events (utterance_id, stage, ts_ms, level, payload_json)"
                    + " VALUES ('utt-old', 'vad', 1100, 'info', '{\"bytes\":1600}')");
        }
        try (TelemetryService svc = serviceFrom(db)) {
            RoundDetail old = svc.queryRound("utt-old");
            assertEquals("vad", old.events().getFirst().stage());
            assertEquals("sess-old", old.events().getFirst().sessionId());
            assertEquals("utt-old", old.events().getFirst().recordId());
            assertNull(old.events().getFirst().seq());
            assertEquals(1600, old.events().getFirst().payload().get("bytes"));

            svc.recordDeviceRound(new TelemetryService.DeviceRoundPayload("rec-new", "sess-new", "dev",
                    "button", 10L, 20L, List.of(
                    identified("later", 100L, "sess-new", "rec-new", 1L, Map.of()),
                    identified("earlier", 900L, "sess-new", "rec-new", 0L, Map.of())
            ), "rec-new"));
            RoundDetail fresh = svc.queryRound("rec-new");
            assertEquals(List.of("earlier", "later"),
                    fresh.events().stream().map(TelemetryEvent::stage).toList());
            assertEquals(List.of(0L, 1L), fresh.events().stream().map(TelemetryEvent::seq).toList());
            assertEquals("sess-new", fresh.events().getFirst().sessionId());
            assertEquals("rec-new", fresh.events().getFirst().recordId());
        }
    }

    private TelemetryService serviceFrom(Path db) {
        return new TelemetryService(new TelemetryProperties(true, db.toString(),
                tmp.resolve("audio").toString(), 7));
    }
}
