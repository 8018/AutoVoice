package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.count;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.ev;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end slice over the real Spring telemetry assembly, real SQLite WAL database and
 * the HTTP ingest/query controllers. Covers the acceptance-critical 2.0 happy path and
 * governance boundaries without a browser or Android device.
 */
@SpringBootTest(classes = TelemetryConfigTest.ConfigTestApp.class, properties = {
        "autovoice.telemetry.enabled=true",
        "autovoice.telemetry.v2-enabled=true",
        "autovoice.telemetry.transcript-capture-enabled=true",
        "autovoice.telemetry.db-path=${java.io.tmpdir}/telemetry-v2-it-${random.uuid}.db",
        "autovoice.telemetry.audio-dir=${java.io.tmpdir}/telemetry-v2-it-audio-${random.uuid}",
        "autovoice.telemetry.access-token=ingest-secret",
        "autovoice.telemetry.admin-token=admin-secret",
        "autovoice.telemetry.viewer-token=viewer-secret"
})
@AutoConfigureMockMvc
class TelemetryV2IntegrationTest {

    private static final String INGEST = "ingest-secret";
    private static final String ADMIN = "admin-secret";
    private static final String VIEWER = "viewer-secret";

    @Autowired MockMvc mvc;
    @Autowired TelemetryService service;
    @Autowired TelemetryProperties properties;
    @Autowired ObjectMapper mapper;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullQueueDrainsWithoutPublishingDuringClose(boolean interrupted, @TempDir Path dir) throws Exception {
        Path db = dir.resolve("race.db");
        try (var owner = new TelemetryService(TelemetryV2TestSupport.props(db, false))) {
            var pipeline = owner.v2Pipeline();
            var publishing = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var notifications = new AtomicInteger();
            pipeline.setLivePublisher(ids -> {
                notifications.incrementAndGet();
                publishing.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("publisher timeout");
                } catch (InterruptedException cause) {
                    throw new AssertionError(cause);
                }
            });
            var first = TelemetryV2TestSupport.envelope(ev("a", "t", "utterance_start", 1L, null).build());
            var repeated = new TelemetryEventV2[BatchIngestPipeline.MAX_EVENTS_PER_SUBMIT];
            java.util.Arrays.fill(repeated, ev("b", "t", "turn_finished", 2L, null).build());
            var batch = TelemetryV2TestSupport.envelope(repeated);
            var restored = new AtomicBoolean();
            Thread closing;
            try {
                assertTrue(pipeline.submit(first));
                assertTrue(publishing.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < BatchIngestPipeline.MAX_QUEUED_EVENTS; i += repeated.length) {
                    assertTrue(pipeline.submit(batch));
                }
                assertFalse(pipeline.submit(first));
                closing = Thread.startVirtualThread(() -> {
                    if (interrupted) Thread.currentThread().interrupt();
                    owner.close();
                    restored.set(Thread.currentThread().isInterrupted());
                });
                await().atMost(5, TimeUnit.SECONDS).until(pipeline::isClosing);
                assertFalse(pipeline.submit(TelemetryV2TestSupport.envelope()));
                if (interrupted) closing.interrupt();
                assertFalse(closing.join(java.time.Duration.ofMillis(200)), "close returned during publish");
            } finally {
                resume.countDown();
            }
            assertTrue(closing.join(java.time.Duration.ofSeconds(10)));
            assertEquals(interrupted, restored.get());
            assertTrue(pipeline.awaitIdle(1000));
            assertNull(pipeline.lastFailure());
            assertEquals(2, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(2, count(db, "SELECT COUNT(DISTINCT event_uid) FROM v2_raw_events WHERE event_uid IN ('a','b')"));
            assertFalse(pipeline.submit(first));
            assertEquals(1, notifications.get());
        }
    }

    @Test
    void ingestQueryGovernanceAndLegacyDualWriteWorkTogether() throws Exception {
        // ---- v2 ingest: 202 immediately, then a deterministic materialized fact ----
        Map<String, Object> envelope = envelope("it-1", "open", "wake", List.of(
                event("e0", "it-1", "utterance_start", "point", 1000, 500, "info", null,
                        null, "vehicle", "vehicle.window.open",
                        Map.of("entryType", "wake", "source", "recording_start")),
                event("e1", "it-1", "vad", "end", 1500, 1000, "info", null,
                        null, "vehicle", null, Map.of("bytes", 3200, "segmentCount", 1)),
                event("e2", "it-1", "local_asr", "point", 1540, 1040, "info", null,
                        null, "vehicle", null, Map.of("text", "打开车窗", "isFinal", true)),
                event("e3", "it-1", "local_nlu", "point", 1555, 1055, "info", null,
                        null, "vehicle", "vehicle.window.open", Map.of("intent", "vehicle/window.open")),
                event("e4", "it-1", "cloud_asr", "point", 1900, null, "info", null,
                        null, "vehicle", null, Map.of("text", "打开车窗", "durationMs", 340)),
                event("e5", "it-1", "device_arbiter", "point", 2000, 1300, "info", "cloud_won",
                        null, "vehicle", null, Map.of("route", "cloud", "reason", "cloud_won")),
                event("e6", "it-1", "execute", "point", 2500, 1420, "info", "applied",
                        null, "vehicle", "vehicle.window.open",
                        Map.of("intent", "vehicle/window.open", "operationId", "vehicle.window.open",
                                "result", "applied")),
                event("e7", "it-1", "tts_cache_hit", "point", 2600, 1490, "info", null,
                        null, "vehicle", null, Map.of("text", "已打开车窗")),
                event("e8", "it-1", "tts_play_start", "start", 2700, 1590, "info", null,
                        null, "vehicle", null, Map.of()),
                event("e9", "it-1", "tts_play_end", "end", 3000, 1890, "info", "completed",
                        null, "vehicle", null, Map.of("result", "completed", "event", "completed")),
                event("e10", "it-1", "turn_finished", "point", 3100, 1990, "info", null,
                        null, "vehicle", null, Map.of("entryType", "wake", "reason", "completed"))
        ));
        MvcResult accepted = mvc.perform(post("/api/v2/telemetry/ingest")
                        .header("X-Telemetry-Token", INGEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(envelope)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.count").value(11))
                .andReturn();
        assertTrue(accepted.getResponse().getContentAsString().contains("\"accepted\":true"));
        assertTrue(service.v2Pipeline().awaitIdle(5_000));

        // ---- Overview, trends, turns and detail ----
        mvc.perform(get("/api/v2/telemetry/overview")
                        .param("from", "0").param("to", "10000")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalTurns").value(1))
                .andExpect(jsonPath("$.abnormalTurns").value(0))
                .andExpect(jsonPath("$.latency.ttfr.p50Ms").value(420))
                .andExpect(jsonPath("$.latency.ttfr.p95Ms").value(420))
                .andExpect(jsonPath("$.latency.ttfa.p50Ms").value(590));
        mvc.perform(get("/api/v2/telemetry/trends")
                        .param("from", "0").param("to", "10000").param("granularity", "1h")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.buckets[0].totalTurns").value(1))
                .andExpect(jsonPath("$.buckets[0].ttfrP50Ms").value(420));

        JsonNode viewerDetail = json(get("/api/v2/telemetry/turns/it-1")
                .header("X-Telemetry-Token", VIEWER));
        assertEquals("it-1", viewerDetail.path("fact").path("turnId").asText());
        assertEquals("wake", viewerDetail.path("fact").path("entryType").asText());
        assertEquals("vehicle", viewerDetail.path("fact").path("domain").asText());
        assertEquals("cloud_won", viewerDetail.path("fact").path("finalRoute").asText());
        assertEquals("[redacted]", viewerDetail.path("fact").path("asrCloud").asText());
        assertTrue(viewerDetail.path("events").toString().contains("[redacted]"));

        JsonNode adminDetail = json(get("/api/v2/telemetry/turns/it-1")
                .header("X-Telemetry-Token", ADMIN));
        assertEquals("打开车窗", adminDetail.path("fact").path("asrCloud").asText());
        assertTrue(adminDetail.path("events").toString().contains("打开车窗"));
        assertEquals(11, adminDetail.path("events").size());

        // ---- gzip ingest + recursive sensitive-key blocking + idempotent replay ----
        Map<String, Object> nestedSecret = Map.of(
                "apiKey", "super-secret-value",
                "nested", Map.of("authorization_token", "bearer-very-secret",
                        "note", "visible-note"));
        Map<String, Object> gzipEnvelope = envelope("it-2", "iflytek", "text", List.of(
                event("g0", "it-2", "utterance_start", "point", 5000, 1000, "info", null,
                        null, "skill", null, Map.of("entryType", "text", "context", nestedSecret)),
                event("g1", "it-2", "first_feedback", "point", 5610, 1610, "info", null,
                        null, "skill", null, Map.of("channel", "stream")),
                event("g2", "it-2", "tts_play_start", "start", 5840, 1840, "info", null,
                        null, "skill", null, Map.of()),
                event("g3", "it-2", "tts_play_end", "end", 6200, 2200, "info", "completed",
                        null, "skill", null, Map.of("event", "completed", "result", "completed")),
                event("g4", "it-2", "turn_finished", "point", 6300, 2300, "info", null,
                        null, "skill", null, Map.of("entryType", "text"))
        ));
        byte[] gzip = gzip(mapper.writeValueAsBytes(gzipEnvelope));
        mvc.perform(post("/api/v2/telemetry/ingest")
                        .header("X-Telemetry-Token", INGEST)
                        .header("Content-Encoding", "gzip")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(gzip))
                .andExpect(status().isAccepted());
        // replay the same envelope: event_uid idempotency must keep counts stable
        mvc.perform(post("/api/v2/telemetry/ingest")
                        .header("X-Telemetry-Token", INGEST)
                        .header("Content-Encoding", "gzip")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(gzip))
                .andExpect(status().isAccepted());
        assertTrue(service.v2Pipeline().awaitIdle(5_000));
        mvc.perform(get("/api/v2/telemetry/overview")
                        .param("from", "0").param("to", "10000")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(jsonPath("$.totalTurns").value(2))
                .andExpect(jsonPath("$.entryTypes.text").value(1));
        JsonNode second = json(get("/api/v2/telemetry/turns/it-2")
                .header("X-Telemetry-Token", ADMIN));
        assertEquals(610, second.path("fact").path("ttfrMs").asInt());
        assertEquals(840, second.path("fact").path("ttfaMs").asInt());
        assertEquals("[blocked]", second.path("events").get(0).path("payload")
                .path("context").path("apiKey").asText());
        assertEquals("[blocked]", second.path("events").get(0).path("payload")
                .path("context").path("nested").path("authorization_token").asText());
        assertEquals("visible-note", second.path("events").get(0).path("payload")
                .path("context").path("nested").path("note").asText());
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + properties.dbPath());
             var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT count(*) FROM v2_raw_events WHERE payload_json LIKE '%super-secret-value%'")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1));
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + properties.dbPath());
             var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT count(*) FROM v2_raw_events")) {
            assertTrue(rs.next());
            assertEquals(16, rs.getInt(1), "duplicate replay must not add raw rows");
        }

        // ---- v1 /round compatibility is materialized into v2 Silver ----
        service.recordDeviceRound(new TelemetryService.DeviceRoundPayload(
                "v1-turn", "v1-session", "dev-legacy", "wake", 8000L, 9000L,
                List.of(new TelemetryEvent("utterance_start", 8000L, "info",
                                Map.of("source", "recording_start")),
                        new TelemetryEvent("vad", 8200L, "info", Map.of("bytes", 1600)),
                        new TelemetryEvent("execute", 8500L, "info",
                                Map.of("intent", "vehicle/window.open", "result", "applied")))));
        assertTrue(service.v2Pipeline().awaitIdle(5_000));
        JsonNode legacy = json(get("/api/v2/telemetry/turns/v1-turn")
                .header("X-Telemetry-Token", ADMIN));
        assertEquals("wake", legacy.path("fact").path("entryType").asText());
        assertEquals("vehicle", legacy.path("fact").path("domain").asText());
        mvc.perform(get("/api/v2/telemetry/turns")
                        .param("from", "0").param("to", "10000")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));

        // ---- RBAC and audio audit (SEC-01..SEC-04) ----
        mvc.perform(get("/api/v2/telemetry/overview").param("from", "0").param("to", "10000")
                        .header("X-Telemetry-Token", INGEST))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v2/telemetry/ingest")
                        .header("X-Telemetry-Token", VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/telemetry/audio/diagnostic").param("deviceId", "dev-1")
                        .header("X-Telemetry-Token", INGEST))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/telemetry/audio/it-1.wav")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isUnauthorized());
        // SEC-06: encoded traversal must be rejected by routing or the audio filename guard.
        mvc.perform(get("/api/telemetry/audio/..%2Ftelemetry.db")
                        .header("X-Telemetry-Token", ADMIN))
                .andExpect(status().is4xxClientError());

        mvc.perform(post("/api/telemetry/audio/diagnostic")
                        .param("deviceId", "dev-1").param("durationMs", "60000")
                        .header("X-Telemetry-Token", ADMIN))
                .andExpect(status().isOk());
        service.saveAudio("it-1", new byte[3200], "dev-1");
        assertTrue(service.v2Pipeline().awaitIdle(5_000));
        mvc.perform(get("/api/telemetry/audio/it-1.wav")
                        .header("X-Telemetry-Token", ADMIN))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/telemetry/audio/diagnostic")
                        .param("deviceId", "dev-1")
                        .header("X-Telemetry-Token", ADMIN))
                .andExpect(status().isOk());
        assertTrue(service.v2Pipeline().awaitIdle(5_000));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + properties.dbPath());
             var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT action, actor_role FROM v2_audio_audit_log ORDER BY id")) {
            List<String> actions = new ArrayList<>();
            while (rs.next()) actions.add(rs.getString(1) + ":" + rs.getString(2));
            assertEquals(List.of("OPEN_WINDOW:admin", "READ_AUDIO:admin", "CLOSE_WINDOW:admin"), actions);
        }

        // ---- malformed envelope and navigation drill-down endpoint ----
        mvc.perform(post("/api/v2/telemetry/ingest")
                        .header("X-Telemetry-Token", INGEST)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"schemaVersion\":1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v2/telemetry/domains/navigation")
                        .param("from", "0").param("to", "10000")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operations.length()").value(13));
        mvc.perform(get("/api/v2/telemetry/compare")
                        .param("from", "0").param("to", "10000")
                        .param("leftSpec", "flavor:open").param("rightSpec", "flavor:iflytek")
                        .header("X-Telemetry-Token", VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.left.n").value(1))
                .andExpect(jsonPath("$.right.n").value(1));
        assertFalse(mapper.writeValueAsString(service.v2Pipeline().store().findTurnFact("it-1"))
                .contains("super-secret"));
    }

    private JsonNode json(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        MvcResult result = mvc.perform(builder).andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private static Map<String, Object> envelope(String turnPrefix, String flavor, String entryType,
                                                List<Map<String, Object>> events) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", 2);
        envelope.put("deviceId", flavor.equals("open") ? "dev-1" : "dev-2");
        envelope.put("deviceModel", "Xiaomi 14");
        envelope.put("appFlavor", flavor);
        envelope.put("appVersion", "1.5.0-test");
        envelope.put("configVersion", "cfg-it");
        envelope.put("networkType", "wifi");
        envelope.put("clientHealth", Map.of("seqStart", 1, "seqEnd", 1,
                "droppedJson", 0, "droppedAudio", 0, "bufferedRounds", 0));
        envelope.put("events", events);
        return envelope;
    }

    private static Map<String, Object> event(String uid, String turnId, String stage, String phase,
                                              long epochMs, long monoMs, String level, String result,
                                              String reason, String domain, String operationId,
                                              Map<String, Object> payload) {
        return event(uid, turnId, stage, phase, epochMs, Long.valueOf(monoMs), level, result,
                reason, domain, operationId, payload);
    }

    private static Map<String, Object> event(String uid, String turnId, String stage, String phase,
                                              long epochMs, Long monoMs, String level, String result,
                                              String reason, String domain, String operationId,
                                              Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventUid", uid);
        event.put("turnId", turnId);
        event.put("sessionId", "session-" + turnId);
        event.put("spanId", uid.equals("e1") || uid.equals("g1") ? "span-" + uid : null);
        event.put("parentSpanId", null);
        event.put("emitter", "client");
        event.put("stage", stage);
        event.put("phase", phase);
        event.put("eventEpochMs", epochMs);
        event.put("deviceMonoMs", monoMs);
        event.put("durationMs", null);
        event.put("level", level);
        event.put("result", result);
        event.put("reason", reason);
        event.put("domain", domain);
        event.put("operationId", operationId);
        event.put("payload", payload);
        return event;
    }

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        }
        return out.toByteArray();
    }
}
