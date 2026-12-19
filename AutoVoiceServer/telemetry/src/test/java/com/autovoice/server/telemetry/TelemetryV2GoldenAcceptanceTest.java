package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * G2 golden-sample integration gate (docs/telemetry-v2/05-g2-fixtures.md).
 *
 * <p>Replays {@code tools/voice_quality/g2.json} through the real {@link BatchIngestPipeline}
 * with a deterministic controllable clock set to each batch's {@code deliveryAtMs}, checks the
 * documented phase invariants through {@link TelemetryV2QueryService}, exports the final state
 * exactly as the HTTP query layer returns it, and then runs the independent
 * {@code tools/voice_quality/audit_v2.py} against a consistent SQLite backup. Any parity
 * difference is surfaced both by the phase checks and by a non-zero audit exit code; this test
 * deliberately does not weaken fixture expectations.</p>
 */
class TelemetryV2GoldenAcceptanceTest {

    private static final long PIPELINE_IDLE_TIMEOUT_MS = 10_000L;
    private static final long AUDIT_TIMEOUT_SECONDS = 120L;
    private static final int TURNS_PAGE_SIZE = 3;

    @TempDir
    Path tempDir;

    @Test
    void g2GoldenFixtureReplaysThroughRealEngineAndPassesIndependentAudit() throws Exception {
        Path repoRoot = locateRepoRoot();
        Path fixturePath = repoRoot.resolve("tools/voice_quality/g2.json");
        Path auditPath = repoRoot.resolve("tools/voice_quality/audit_v2.py");
        assertTrue(Files.isRegularFile(auditPath), "missing independent audit script: " + auditPath);

        // The HTTP boundary (Spring Boot's Jackson) ignores unknown JSON properties. The fixture's
        // bad-payload batch also carries the replay-only "payloadJson" marker, which is not part of
        // TelemetryEventV2 and must not reach the wire DTO; the event's payload.bad_payload=true is
        // what the ingest path records. Disable unknown-property failure to mirror that boundary.
        ObjectMapper mapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        JsonNode fixture = mapper.readTree(fixturePath.toFile());
        assertEquals(2, fixture.path("schemaVersion").asInt(), "g2 fixture schemaVersion");
        JsonNode window = fixture.path("window");
        long from = window.path("from").asLong();
        long to = window.path("to").asLong();
        String granularity = fixture.path("granularity").asText("5m");

        Map<String, JsonNode> batchesById = new LinkedHashMap<>();
        for (JsonNode batch : fixture.path("batches")) {
            String id = batch.path("id").asText();
            assertFalse(id.isBlank(), "fixture batch id is missing");
            assertFalse(batchesById.containsKey(id), "duplicate fixture batch id: " + id);
            batchesById.put(id, batch);
        }

        Path dbPath = tempDir.resolve("g2-replay.db");
        Path audioDir = tempDir.resolve("audio");
        Path exportDir = tempDir.resolve("export");
        Path backupPath = tempDir.resolve("g2-audit-backup.db");
        TelemetryProperties props = new TelemetryProperties(true, dbPath.toString(), audioDir.toString(), 7,
                "", "", false, 1024L * 1024L * 1024L, "", true, false);
        AtomicLong testClock = new AtomicLong(from);
        TelemetryV2QueryService queries = new TelemetryV2QueryService(props, new LiveTailBroker(),
                new ObjectMapper(), Clock.fixed(Instant.ofEpochMilli(to), ZoneOffset.UTC));

        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props, testClock::get)) {
            for (JsonNode phase : fixture.path("delivery")) {
                String phaseName = phase.path("phase").asText();
                assertFalse(phaseName.isBlank(), "delivery phase name is missing");
                boolean duplicatePhase = "duplicate".equals(phaseName);
                Map<String, Object> g204BeforeDuplicate = duplicatePhase
                        ? queries.detail("G2-04", true, false) : null;

                for (JsonNode batchIdNode : phase.path("batchIds")) {
                    String batchId = batchIdNode.asText();
                    JsonNode batch = batchesById.get(batchId);
                    assertNotNull(batch, "delivery references unknown batch: " + batchId);
                    // submission reads the clock synchronously, so received_ms equals this batch's
                    // deterministic delivery time (the late batch already carries its +1200ms).
                    testClock.set(batch.path("deliveryAtMs").asLong());
                    TelemetryEnvelopeV2 envelope =
                            mapper.treeToValue(batch.path("envelope"), TelemetryEnvelopeV2.class);
                    assertTrue(pipeline.submit(envelope), "pipeline rejected fixture batch " + batchId);
                    assertTrue(pipeline.awaitIdle(PIPELINE_IDLE_TIMEOUT_MS),
                            () -> "pipeline did not drain fixture batch " + batchId
                                    + "; lastFailure=" + pipeline.lastFailure());
                }

                assertNull(pipeline.lastFailure(), "writer failed during phase " + phaseName);
                assertPhaseMatchesFixture(mapper, queries, dbPath, fixture, phaseName);
                if (duplicatePhase) {
                    assertEquals(g204BeforeDuplicate, queries.detail("G2-04", true, false),
                            "duplicate phase must not change G2-04 fact, revision, events or operations");
                }
            }

            assertTrue(pipeline.awaitIdle(PIPELINE_IDLE_TIMEOUT_MS), "pipeline did not become idle after replay");
            assertNull(pipeline.lastFailure(), "writer failed during G2 replay");

            exportResponses(mapper, queries, fixture, exportDir);
            // VACUUM INTO takes a consistent snapshot that includes committed WAL frames while the
            // writer connection is still open; the audit then opens this backup strictly read-only.
            backupDatabase(dbPath, backupPath);
        }

        String auditOutput = runIndependentAudit(repoRoot, auditPath, backupPath, exportDir, fixturePath);
        System.out.println("audit_v2.py exit=0\n" + auditOutput);
        JsonNode auditSummary = mapper.readTree(auditOutput);
        assertTrue(auditSummary.path("ok").asBoolean(), () -> "audit_v2.py did not report ok=true:\n" + auditOutput);
        assertEquals(0, auditSummary.path("differenceCount").asInt(),
                () -> "audit_v2.py reported differences:\n" + auditOutput);
    }

    /**
     * After a delivery phase every turn must match its final expected fact, except for the
     * complete overrides listed in {@code expected.phaseOverrides[phase]}. The fixture-only
     * {@code eventCount} expectation is checked against the raw-event rows in SQLite.
     */
    private static void assertPhaseMatchesFixture(ObjectMapper mapper, TelemetryV2QueryService queries,
                                                  Path dbPath, JsonNode fixture, String phaseName)
            throws Exception {
        JsonNode window = fixture.path("window");
        long from = window.path("from").asLong();
        long to = window.path("to").asLong();
        TelemetryV2QueryService.Filter filter = TelemetryV2QueryService.Filter.of(from, to);

        Map<String, Object> page = queries.turns(TelemetryV2QueryService.TurnsQuery.of(filter), false);
        assertNotNull(page.get("items"), "turns page has no items");
        List<?> rawItems = (List<?>) page.get("items");
        Map<String, Map<String, Object>> actualByTurn = new LinkedHashMap<>();
        for (Object rawItem : rawItems) {
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) rawItem;
            actualByTurn.put((String) item.get("turnId"), item);
        }
        assertEquals(fixture.path("turns").size(), rawItems.size(),
                "phase " + phaseName + ": materialized turn count");
        assertEquals(fixture.path("turns").size(), ((Number) page.get("total")).intValue(),
                "phase " + phaseName + ": turns total");
        assertEquals(fixture.path("turns").size(), actualByTurn.size(),
                "phase " + phaseName + ": distinct turn ids");

        Map<String, Long> rawCounts = rawEventCounts(dbPath);
        JsonNode overrides = fixture.path("expected").path("phaseOverrides").path(phaseName);
        assertTrue(overrides.isObject(), "fixture phaseOverrides has no phase " + phaseName);

        for (JsonNode turn : fixture.path("turns")) {
            String turnId = turn.path("id").asText();
            ObjectNode expected = (ObjectNode) turn.path("expected").deepCopy();
            JsonNode override = overrides.path(turnId);
            if (override.isObject()) expected.setAll((ObjectNode) override);

            Map<String, Object> actual = actualByTurn.get(turnId);
            assertNotNull(actual, "phase " + phaseName + ": missing turn " + turnId);
            Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                String where = "phase " + phaseName + " turn " + turnId + " field " + key;
                if ("eventCount".equals(key)) {
                    assertEquals(field.getValue().asLong(), rawCounts.getOrDefault(turnId, 0L).longValue(), where);
                } else {
                    assertFactValue(field.getValue(), actual.get(key), where);
                }
            }
        }
    }

    private static void assertFactValue(JsonNode expected, Object actual, String where) {
        if (expected == null || expected.isNull()) {
            assertNull(actual, where);
        } else if (expected.isIntegralNumber()) {
            assertTrue(actual instanceof Number,
                    where + ": expected integer " + expected + " but was " + actual);
            assertEquals(expected.asLong(), ((Number) actual).longValue(), where);
        } else if (expected.isBoolean()) {
            assertEquals(expected.asBoolean(), actual, where);
        } else if (expected.isTextual()) {
            assertEquals(expected.asText(), actual, where);
        } else {
            fail(where + ": unsupported expected JSON value " + expected);
        }
    }

    private static Map<String, Long> rawEventCounts(Path dbPath) throws Exception {
        Map<String, Long> counts = new HashMap<>();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            try (ResultSet rs = statement.executeQuery(
                    "SELECT turn_id, COUNT(*) FROM v2_raw_events GROUP BY turn_id")) {
                while (rs.next()) counts.put(rs.getString(1), rs.getLong(2));
            }
        }
        return counts;
    }

    /** Exports the raw query-service responses in the directory layout audit_v2.py consumes. */
    private static void exportResponses(ObjectMapper mapper, TelemetryV2QueryService queries,
                                        JsonNode fixture, Path exportDir) throws Exception {
        Files.createDirectories(exportDir);
        JsonNode window = fixture.path("window");
        long from = window.path("from").asLong();
        long to = window.path("to").asLong();
        TelemetryV2QueryService.Filter filter = TelemetryV2QueryService.Filter.of(from, to);

        writeJson(mapper, exportDir.resolve("overview.json"), queries.overview(filter, false));
        writeJson(mapper, exportDir.resolve("trends.json"),
                queries.trends(filter, fixture.path("granularity").asText("5m")));
        writeJson(mapper, exportDir.resolve("navigation.json"), queries.navigation(filter));
        JsonNode compareSpec = fixture.path("compare");
        writeJson(mapper, exportDir.resolve("compare.json"), queries.compare(from, to,
                compareSpec.path("leftSpec").asText(), compareSpec.path("rightSpec").asText()));

        String cursor = null;
        int pageNumber = 0;
        do {
            TelemetryV2QueryService.TurnsQuery query = new TelemetryV2QueryService.TurnsQuery(filter,
                    null, null, null, null, null, null, null, null, cursor, TURNS_PAGE_SIZE);
            Map<String, Object> page = queries.turns(query, false);
            pageNumber++;
            writeJson(mapper, exportDir.resolve(String.format("turns-page-%03d.json", pageNumber)), page);
            Object next = page.get("nextCursor");
            cursor = next == null ? null : String.valueOf(next);
        } while (cursor != null);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("from", from);
        manifest.put("to", to);
        manifest.put("filters", Map.of());
        writeJson(mapper, exportDir.resolve("manifest.json"), manifest);
    }

    private static void writeJson(ObjectMapper mapper, Path path, Object value) throws IOException {
        mapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), value);
    }

    private static void backupDatabase(Path dbPath, Path backupPath) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=10000");
            String target = backupPath.toAbsolutePath().toString().replace('\\', '/').replace("'", "''");
            statement.execute("VACUUM INTO '" + target + "'");
        }
        assertTrue(Files.isRegularFile(backupPath), "VACUUM INTO did not create " + backupPath);
    }

    private static String runIndependentAudit(Path repoRoot, Path auditPath, Path backupPath,
                                              Path exportDir, Path fixturePath) throws Exception {
        ProcessBuilder processBuilder = new ProcessBuilder("python", "-B", auditPath.toString(),
                "--db", backupPath.toString(),
                "--export", exportDir.toString(),
                "--expected", fixturePath.toString(),
                "--pretty");
        processBuilder.directory(repoRoot.toFile());
        processBuilder.redirectErrorStream(true);
        Process process = processBuilder.start();

        ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                in.transferTo(outputBytes);
            } catch (IOException ignored) {
                // The process exited or closed its stream; keep whatever output was captured.
            }
        }, "g2-audit-output");
        reader.setDaemon(true);
        reader.start();

        boolean finished = process.waitFor(AUDIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            reader.join(5_000L);
            fail("audit_v2.py did not finish within " + AUDIT_TIMEOUT_SECONDS + "s; output so far:\n"
                    + outputBytes.toString(StandardCharsets.UTF_8));
        }
        reader.join(30_000L);
        String output = outputBytes.toString(StandardCharsets.UTF_8);
        int exitCode = process.exitValue();
        assertEquals(0, exitCode,
                () -> "independent audit_v2.py rejected the G2 replay (exit " + exitCode + "):\n" + output);
        return output;
    }

    /** Gradle runs tests from AutoVoiceServer/telemetry; walk up until the repo fixture is found. */
    private static Path locateRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (Path candidate = cwd; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve("tools/voice_quality/g2.json"))
                    && Files.isRegularFile(candidate.resolve("tools/voice_quality/audit_v2.py"))) {
                return candidate;
            }
        }
        throw new IllegalStateException("Cannot locate repository root containing "
                + "tools/voice_quality/g2.json and tools/voice_quality/audit_v2.py from " + cwd);
    }
}
