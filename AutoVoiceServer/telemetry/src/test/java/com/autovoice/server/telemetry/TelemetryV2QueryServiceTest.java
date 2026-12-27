package com.autovoice.server.telemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Service-level integration tests against a real temporary SQLite schema. The DDL is copied
 * from docs/telemetry-v2/02-architecture-implementation-acceptance.md §1.4 plus the four raw
 * event metadata columns from the implementation contract §8.
 */
class TelemetryV2QueryServiceTest {

    private static final long W_FROM = 1_000_000L;
    private static final long W_TO = 1_600_000L;
    private static final long FIXED_NOW = 123_456_789L;

    @TempDir
    Path tmp;
    private String db;
    private TelemetryProperties props;
    private LiveTailBroker broker;
    private TelemetryV2QueryService service;

    @BeforeEach
    void setUp() {
        db = tmp.resolve("telemetry.db").toString();
        props = new TelemetryProperties(true, db, tmp.resolve("audio").toString(), 7,
                "", "", false, 1L << 30, "", true, true);
        broker = new LiveTailBroker();
        service = new TelemetryV2QueryService(props, new ObjectMapper(),
                Clock.fixed(Instant.ofEpochMilli(FIXED_NOW), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        service.closeSummaryRefresher();
        broker.close();
    }

    @Test
    void queryConnectionsCannotWriteEvenIfQueryOnlyPragmaIsReset() throws Exception {
        var store = new SqliteTelemetryStore(db);
        store.init();
        store.enableQualityReads();
        TelemetryV2SqlSupport.SqlWork<Void> probe = tx -> {
            assertReadOnly(tx.c);
            return null;
        };
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "read", probe);
        try (var connection = store.qualityRead()) {
            assertReadOnly(connection);
        }
    }

    private static void assertReadOnly(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("PRAGMA query_only=OFF");
            var error = assertThrows(SQLException.class, () -> statement.execute("CREATE TABLE probe(id INTEGER)"));
            assertEquals(8, error.getErrorCode(), "SQLite must refuse the write with SQLITE_READONLY");
        }
    }

    @Test
    void filterDimensionsRemainDistinctOnColdAndWarmReads() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            var row = new Fact("fact", W_FROM + 10);
            row.appVersion = "one|two";
            row.entryType = "wake";
            insertFact(c, row);
        }
        var a = new TelemetryV2QueryService.Filter(W_FROM, W_TO, null, "one|two", "wake", null, null);
        var b = new TelemetryV2QueryService.Filter(W_FROM, W_TO, null, "one", "two|wake", null, null);
        var cold = new TelemetryV2QueryService(props, new ObjectMapper(),
                Clock.fixed(Instant.ofEpochMilli(FIXED_NOW), ZoneOffset.UTC));
        try {
            for (boolean compare : List.of(true, false)) {
                assertEquals(1L, number(service.overview(a, compare).get("totalTurns")));
                var reference = cold.overview(b, compare);
                assertEquals(0L, number(reference.get("totalTurns")));
                assertEquals(reference, service.overview(b, compare));
            }
            for (String bucket : List.of("5m", "1h", "1d")) {
                service.trends(a, bucket);
                assertEquals(cold.trends(b, bucket), service.trends(b, bucket));
            }
        } finally {
            cold.closeSummaryRefresher();
        }
    }

    @Test
    void summarySnapshotsProtectNestedMapsAndListsOnMissAndHit() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            insertFact(c, new Fact("fact", W_FROM + 10));
        }
        var window = TelemetryV2QueryService.Filter.of(W_FROM, W_TO);
        for (int pass = 0; pass < 2; pass++) {
            var overview = service.overview(window, true);
            assertThrows(UnsupportedOperationException.class, () -> overview.put("totalTurns", 999L));
            assertThrows(UnsupportedOperationException.class, () -> ((Map<?, ?>) overview.get("latency")).clear());
            var buckets = (List<?>) service.trends(window, "5m").get("buckets");
            assertThrows(UnsupportedOperationException.class, () -> ((Map<?, ?>) buckets.getFirst()).clear());
            assertThrows(UnsupportedOperationException.class, buckets::clear);
            assertEquals(1L, number(overview.get("totalTurns")));
        }
    }

    // ------------------------------------------------------------------ empty schema

    @Test
    void emptyOrMissingSchemaReturnsContractShapedEmptyResults() throws Exception {
        TelemetryV2QueryService.Filter window = TelemetryV2QueryService.Filter.of(W_FROM, W_TO);
        Map<String, Object> ov = service.overview(window, true);

        assertEquals(W_FROM, ((Number) ov.get("from")).longValue());
        assertEquals(W_TO, ((Number) ov.get("to")).longValue());
        assertEquals(FIXED_NOW, ((Number) ov.get("asOfMs")).longValue());
        assertEquals("v2", ov.get("metricVersion"));
        assertEquals(0L, number(ov.get("totalTurns")));
        assertEquals(0L, number(ov.get("abnormalTurns")));
        assertNull(ov.get("abnormalRate"));
        assertEquals(0L, number(ov.get("missingTerminalTurns")));
        assertEquals(4, map(ov.get("failureBreakdown")).size());
        for (Object v : map(ov.get("failureBreakdown")).values()) assertEquals(0L, number(v));
        Map<String, Object> latency = map(ov.get("latency"));
        assertEquals(List.of("ttfr", "ttfa", "localNluMs", "cloudAsrMs", "llmTotalMs", "llmTtftMs",
                "arbiterWaitMs", "ttsSynthMs", "ttsStartupMs"), new ArrayList<>(latency.keySet()));
        for (String key : latency.keySet()) {
            Map<String, Object> item = map(latency.get(key));
            assertEquals(0L, number(item.get("count")));
            assertNull(item.get("p50Ms"));
            assertNull(item.get("p95Ms"));
            assertNull(item.get("p99Ms"));
            assertTrue(item.containsKey("count"));
            assertTrue(item.containsKey("p50Ms"));
            if (key.equals("ttfr") || key.equals("ttfa")) assertEquals(0L, number(item.get("invalidCount")));
            else assertFalse(item.containsKey("invalidCount"));
        }
        assertEquals(6, map(ov.get("routes")).size());
        assertEquals(7, map(ov.get("cloudRoutes")).size());
        Map<String, Object> cache = map(ov.get("cache"));
        assertEquals(0L, number(cache.get("hit")));
        assertNull(cache.get("hitRate"));
        assertEquals(3, map(ov.get("bargeIn")).size());
        assertEquals(6, map(ov.get("entryTypes")).size());
        assertEquals(3, map(ov.get("flavors")).size());
        assertTrue(map(ov.get("domains")).isEmpty());
        Map<String, Object> dq = map(ov.get("dataQuality"));
        assertNull(dq.get("clockSkewP50Ms"));
        assertNull(dq.get("clockSkewP95Ms"));
        Map<String, Object> completeness = map(ov.get("completeness"));
        assertEquals(0L, number(completeness.get("receivedTurns")));
        assertEquals(0L, number(completeness.get("seqDelta")));
        assertNull(completeness.get("rate"));
        Map<String, Object> filters = map(ov.get("availableFilters"));
        assertEquals(List.of(), filters.get("devices"));
        assertEquals(List.of(), filters.get("versions"));
        assertEquals(List.of(), filters.get("flavors"));
        Map<String, Object> comparison = map(ov.get("comparison"));
        assertEquals(8, comparison.size());
        assertEquals(0L, number(comparison.get("previousTotalTurns")));
        assertNull(comparison.get("previousAbnormalRate"));
        assertNull(comparison.get("abnormalRateDelta"));
        assertNull(comparison.get("currentTtfrP95Ms"));
        assertNull(comparison.get("previousTtfrP95Ms"));
        assertNull(comparison.get("currentTtfaP95Ms"));
        assertNull(comparison.get("previousTtfaP95Ms"));
        // A read must not create the database file before the write engine has initialized it.
        assertFalse(Files.exists(Path.of(db)));

        Map<String, Object> trends = service.trends(window, null);
        assertEquals("5m", trends.get("granularity"));
        assertEquals(List.of(), trends.get("buckets"));

        Map<String, Object> turns = service.turns(TelemetryV2QueryService.TurnsQuery.of(window), false);
        assertEquals(List.of(), turns.get("items"));
        assertEquals(0L, number(turns.get("total")));
        assertNull(turns.get("nextCursor"));

        assertThrows(TelemetryV2QueryService.NotFound.class, () -> service.detail("missing", true, false));
        assertThrows(TelemetryV2QueryService.NotFound.class, () -> service.detail("missing"));

        Map<String, Object> nav = service.navigation(window);
        List<Map<String, Object>> operations = list(nav.get("operations"));
        assertEquals(13, operations.size());
        for (int i = 0; i < operations.size(); i++) {
            Map<String, Object> op = operations.get(i);
            assertEquals(TelemetrySchemaV2.NAVIGATION_OPERATIONS.get(i), op.get("operation"));
            assertEquals(0L, number(op.get("total")));
            assertNull(op.get("successRate"));
            assertNull(op.get("p50Ms"));
            assertNull(op.get("p95Ms"));
            assertEquals(11, map(op.get("outcomes")).size());
            assertEquals(TelemetrySchemaV2.NAVIGATION_OUTCOMES, new ArrayList<>(map(op.get("outcomes")).keySet()));
            assertEquals(List.of(), op.get("samples"));
            assertEquals(List.of(), op.get("sampleTurnIds"));
            assertEquals(List.of(), op.get("sampleOperationUids"));
        }
        Map<String, Object> handshakes = map(nav.get("handshakes"));
        assertEquals(List.of("navigation_proposal_v1", "legacy", "declined"),
                new ArrayList<>(handshakes.keySet()));
        assertEquals(0L, number(handshakes.get("legacy")));

        Map<String, Object> compare = service.compare(W_FROM, W_TO, "flavor:open", "flavor:iflytek");
        assertEquals(0L, number(map(compare.get("left")).get("n")));
        assertEquals(0L, number(map(compare.get("right")).get("n")));
        assertEquals(7, list(compare.get("rows")).size());
        Map<String, Object> comparability = map(compare.get("comparability"));
        assertEquals(false, comparability.get("comparable"));
        assertFalse(list(comparability.get("warnings")).isEmpty());
        assertTrue(map(map(comparability.get("leftDistribution")).get("entry")).isEmpty());
        assertTrue(map(map(comparability.get("leftDistribution")).get("device")).isEmpty());

        // An existing but completely empty SQLite file (tables not created yet) is also empty-shaped.
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            // just create the file
        }
        assertTrue(Files.exists(Path.of(db)));
        Map<String, Object> ov2 = service.overview(window, false);
        assertEquals(0L, number(ov2.get("totalTurns")));
        assertNull(ov2.get("comparison"));
        assertEquals(List.of(), service.trends(window, "1h").get("buckets"));
        assertEquals(List.of(), service.turns(TelemetryV2QueryService.TurnsQuery.of(window), true).get("items"));
    }

    // ------------------------------------------------------------------ overview

    @Test
    void overviewComputesExactCountsQuantilesDomainsComparisonAndCompleteness() throws Exception {
        try (Connection c = open()) {
            createSchema(c);

            Fact t0 = new Fact("t0", 500_000L);
            t0.ttfrMs = 50L;
            t0.ttfaMs = 60L;
            insertFact(c, t0);

            Fact t1 = new Fact("t1", 1_000_000L);
            t1.ttfrMs = 100L;
            t1.ttfaMs = 200L;
            t1.clockSkewMs = 10L;
            insertFact(c, t1);

            Fact t2 = new Fact("t2", 1_050_000L);
            t2.entryType = "button";
            t2.domain = "navigation";
            t2.operationId = "nav.plan";
            t2.ttfrMs = 200L;
            t2.ttfaMs = null;
            t2.primaryFailure = "execution";
            t2.finalRoute = "local_priority";
            t2.cloudRoute = "nlu-traditional";
            t2.ttsCacheState = "miss";
            t2.clockSkewMs = 20L;
            t2.hasBadPayload = 1;
            t2.hasLateEvent = 1;
            insertFact(c, t2);

            Fact t3 = new Fact("t3", 1_100_000L);
            t3.deviceId = "d2";
            t3.appFlavor = "iflytek";
            t3.appVersion = "2.0.0";
            t3.entryType = "text";
            t3.domain = "unknown";
            t3.operationId = "free.text";
            t3.ttfrMs = 300L;
            t3.ttfaMs = 300L;
            t3.latencyState = "invalid";
            t3.finalRoute = "local_fallback_timeout";
            t3.cloudRoute = "absent";
            t3.ttsCacheState = "mixed";
            t3.clockSkewMs = 30L;
            insertFact(c, t3);

            Fact t4 = new Fact("t4", 1_150_000L);
            t4.deviceId = "d2";
            t4.appFlavor = "iflytek";
            t4.appVersion = "2.0.0";
            t4.primaryFailure = "arbiter";
            t4.finalRoute = "both_failed";
            t4.cloudRoute = "absent";
            t4.ttsCacheState = "absent";
            t4.ttfrMs = 400L;
            t4.ttfaMs = 400L;
            t4.clockSkewMs = 40L;
            t4.endEpochMs = null;
            insertFact(c, t4);

            insertFact(c, new Fact("t9", 1_700_000L));

            try (PreparedStatement ps = c.prepareStatement("INSERT INTO v2_device_ingest_health(device_id, "
                    + "app_flavor, bucket_5m, seq_delta, dropped_json, dropped_audio, received_ms) "
                    + "VALUES (?,?,?,?,?,?,?)")) {
                health(ps, "d1", "open", 900_000L, 3, 1, 0);
                health(ps, "d2", "iflytek", 900_000L, 2, 0, 1);
                health(ps, "d2", "iflytek", 1_800_000L, 99, 0, 0); // outside: ceil(to)=1_800_000
                health(ps, "d1", "open", 600_000L, 99, 0, 0); // outside: floor(from)=900_000
            }
        }

        TelemetryV2QueryService.Filter window = TelemetryV2QueryService.Filter.of(W_FROM, W_TO);
        Map<String, Object> ov = service.overview(window, true);
        assertEquals(4L, number(ov.get("totalTurns")));
        assertEquals(2L, number(ov.get("abnormalTurns")));
        assertEquals(0.5, dbl(ov.get("abnormalRate")), 1e-12);
        assertEquals(1L, number(ov.get("missingTerminalTurns")));

        Map<String, Object> failures = map(ov.get("failureBreakdown"));
        assertEquals(1L, number(failures.get("arbiter")));
        assertEquals(1L, number(failures.get("execution")));
        assertEquals(0L, number(failures.get("playback")));
        assertEquals(0L, number(failures.get("timeout")));

        Map<String, Object> latency = map(ov.get("latency"));
        Map<String, Object> ttfr = map(latency.get("ttfr"));
        assertEquals(3L, number(ttfr.get("count"))); // t3 invalid excluded
        assertEquals(200L, number(ttfr.get("p50Ms")));
        assertEquals(400L, number(ttfr.get("p95Ms")));
        assertEquals(400L, number(ttfr.get("p99Ms")));
        assertEquals(1L, number(ttfr.get("invalidCount")));
        Map<String, Object> ttfa = map(latency.get("ttfa"));
        assertEquals(2L, number(ttfa.get("count")));
        assertEquals(200L, number(ttfa.get("p50Ms")));
        assertEquals(400L, number(ttfa.get("p95Ms")));
        assertEquals(400L, number(ttfa.get("p99Ms")));
        assertEquals(1L, number(ttfa.get("invalidCount")));
        Map<String, Object> localNlu = map(latency.get("localNluMs"));
        assertEquals(3L, number(localNlu.get("count"))); // same 110 for t1,t2,t4
        assertEquals(110L, number(localNlu.get("p50Ms")));
        assertEquals(110L, number(localNlu.get("p95Ms")));
        assertFalse(localNlu.containsKey("invalidCount"));

        Map<String, Object> routes = map(ov.get("routes"));
        assertEquals(1L, number(routes.get("cloud_won")));
        assertEquals(1L, number(routes.get("local_priority")));
        assertEquals(1L, number(routes.get("local_fallback_timeout")));
        assertEquals(1L, number(routes.get("both_failed")));
        assertEquals(0L, number(routes.get("local_fallback_offline")));
        assertEquals(0L, number(routes.get("absent")));
        Map<String, Object> cloudRoutes = map(ov.get("cloudRoutes"));
        assertEquals(1L, number(cloudRoutes.get("llm")));
        assertEquals(1L, number(cloudRoutes.get("nlu-traditional")));
        assertEquals(2L, number(cloudRoutes.get("absent")));
        assertEquals(0L, number(cloudRoutes.get("multiple")));
        Map<String, Object> cache = map(ov.get("cache"));
        assertEquals(1L, number(cache.get("hit")));
        assertEquals(1L, number(cache.get("miss")));
        assertEquals(1L, number(cache.get("mixed")));
        assertEquals(1L, number(cache.get("absent")));
        assertEquals(0.5, dbl(cache.get("hitRate")), 1e-12);
        Map<String, Object> entryTypes = map(ov.get("entryTypes"));
        assertEquals(2L, number(entryTypes.get("wake")));
        assertEquals(1L, number(entryTypes.get("button")));
        assertEquals(1L, number(entryTypes.get("text")));
        assertEquals(0L, number(entryTypes.get("followup")));
        Map<String, Object> flavors = map(ov.get("flavors"));
        assertEquals(2L, number(flavors.get("open")));
        assertEquals(2L, number(flavors.get("iflytek")));
        assertEquals(0L, number(flavors.get("unknown")));

        Map<String, Object> domains = map(ov.get("domains"));
        assertEquals(List.of("vehicle", "navigation", "unknown"), new ArrayList<>(domains.keySet()));
        Map<String, Object> vehicle = map(domains.get("vehicle"));
        assertEquals(2L, number(vehicle.get("total")));
        assertEquals(1L, number(vehicle.get("abnormal")));
        assertEquals(0.5, dbl(vehicle.get("successRate")), 1e-12);
        assertEquals(400L, number(vehicle.get("ttfrP95Ms")));
        assertEquals(400L, number(vehicle.get("ttfaP95Ms")));
        Map<String, Object> navigation = map(domains.get("navigation"));
        assertEquals(1L, number(navigation.get("total")));
        assertEquals(1L, number(navigation.get("abnormal")));
        assertEquals(0.0, dbl(navigation.get("successRate")), 1e-12);
        assertEquals(200L, number(navigation.get("ttfrP95Ms")));
        assertNull(navigation.get("ttfaP95Ms"));
        Map<String, Object> unknown = map(domains.get("unknown"));
        assertEquals(1L, number(unknown.get("total")));
        assertEquals(0L, number(unknown.get("abnormal")));
        assertEquals(1.0, dbl(unknown.get("successRate")), 1e-12);
        assertNull(unknown.get("ttfrP95Ms"));

        Map<String, Object> dq = map(ov.get("dataQuality"));
        assertEquals(1L, number(dq.get("missingEndTurns")));
        assertEquals(1L, number(dq.get("badPayloadTurns")));
        assertEquals(1L, number(dq.get("lateEventTurns")));
        assertEquals(20L, number(dq.get("clockSkewP50Ms")));
        assertEquals(40L, number(dq.get("clockSkewP95Ms")));

        Map<String, Object> completeness = map(ov.get("completeness"));
        assertEquals(4L, number(completeness.get("receivedTurns")));
        assertEquals(5L, number(completeness.get("seqDelta")));
        assertEquals(1L, number(completeness.get("droppedJson")));
        assertEquals(1L, number(completeness.get("droppedAudio")));
        assertEquals(4.0 / 6.0, dbl(completeness.get("rate")), 1e-12);

        Map<String, Object> available = map(ov.get("availableFilters"));
        assertEquals(List.of("d1", "d2"), available.get("devices"));
        assertEquals(List.of("1.5.0", "2.0.0"), available.get("versions"));
        assertEquals(List.of("open", "iflytek"), available.get("flavors"));

        Map<String, Object> comparison = map(ov.get("comparison"));
        assertEquals(1L, number(comparison.get("previousTotalTurns")));
        assertEquals(0L, number(comparison.get("previousAbnormalTurns")));
        assertEquals(0.0, dbl(comparison.get("previousAbnormalRate")), 1e-12);
        assertEquals(0.5, dbl(comparison.get("abnormalRateDelta")), 1e-12);
        assertEquals(400L, number(comparison.get("currentTtfrP95Ms")));
        assertEquals(50L, number(comparison.get("previousTtfrP95Ms")));
        assertEquals(400L, number(comparison.get("currentTtfaP95Ms")));
        assertEquals(60L, number(comparison.get("previousTtfaP95Ms")));

        // Same window with a dimension filter.
        Map<String, Object> d1 = service.overview(new TelemetryV2QueryService.Filter(W_FROM, W_TO,
                null, null, null, "d1", null), false);
        assertEquals(2L, number(d1.get("totalTurns")));
        assertEquals(1L, number(d1.get("abnormalTurns")));
        assertNull(d1.get("comparison"));
        Map<String, Object> d1Completeness = map(d1.get("completeness"));
        assertEquals(3L, number(d1Completeness.get("seqDelta")));
        assertEquals(1L, number(d1Completeness.get("droppedJson")));
        assertEquals(0.5, dbl(d1Completeness.get("rate")), 1e-12);
        // Available filters still describe the whole window.
        assertEquals(List.of("d1", "d2"), map(d1.get("availableFilters")).get("devices"));

        Map<String, Object> navOnly = service.overview(new TelemetryV2QueryService.Filter(W_FROM, W_TO,
                null, null, null, null, "navigation"), true);
        assertEquals(1L, number(navOnly.get("totalTurns")));
        assertEquals(1.0, dbl(navOnly.get("abnormalRate")), 1e-12);
        Map<String, Object> navComparison = map(navOnly.get("comparison"));
        assertEquals(0L, number(navComparison.get("previousTotalTurns")));
        assertNull(navComparison.get("previousAbnormalRate"));
        assertNull(navComparison.get("abnormalRateDelta"));
        assertNull(navComparison.get("previousTtfrP95Ms"));

        assertEquals(1L, number(service.overview(new TelemetryV2QueryService.Filter(W_FROM, W_TO,
                null, null, "text", null, null), false).get("totalTurns")));
        assertEquals(2L, number(service.overview(new TelemetryV2QueryService.Filter(W_FROM, W_TO,
                "iflytek", null, null, null, null), false).get("totalTurns")));
        assertEquals(2L, number(service.overview(new TelemetryV2QueryService.Filter(W_FROM, W_TO,
                null, "2.0.0", null, null, null), false).get("totalTurns")));

        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.overview(new TelemetryV2QueryService.Filter(-1, 10, null, null, null, null, null), false));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.overview(TelemetryV2QueryService.Filter.of(10, 10), false));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.overview(TelemetryV2QueryService.Filter.of(0, 604_800_001L), false));
    }

    // ------------------------------------------------------------------ trends

    @Test
    void trendsMergeRollupsPerGranularityAndFallBackToFactsWhenInconsistent() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            Fact a = new Fact("a", 0L);
            a.ttfrMs = 10L;
            a.ttfaMs = 20L;
            insertFact(c, a);

            Fact b = new Fact("b", 1_000L);
            b.ttfrMs = 30L;
            b.ttfaMs = 40L;
            b.primaryFailure = "execution";
            b.finalRoute = "local_priority";
            b.hasLateEvent = 1;
            insertFact(c, b);

            Fact cFact = new Fact("c", 300_000L);
            cFact.ttfrMs = 50L;
            cFact.ttfaMs = 60L;
            cFact.primaryFailure = "playback";
            cFact.finalRoute = "both_failed";
            cFact.hasBadPayload = 1;
            insertFact(c, cFact);

            Fact d = new Fact("d", 300_001L);
            d.ttfrMs = 999L;
            d.ttfaMs = 999L;
            d.latencyState = "invalid";
            d.finalRoute = "absent";
            d.endEpochMs = null;
            insertFact(c, d);

            Fact e = new Fact("e", 300_002L);
            e.ttfrMs = null;
            e.ttfaMs = 100L;
            e.endEpochMs = null;
            e.primaryFailure = "timeout";
            e.finalRoute = "local_fallback_offline";
            e.entryType = "text";
            insertFact(c, e);

            syncRollups(c);
        }

        TelemetryV2QueryService.Filter window = TelemetryV2QueryService.Filter.of(0, 600_000L);
        Map<String, Object> ov = service.overview(window, false);
        assertEquals(5L, number(ov.get("totalTurns")));
        assertEquals(3L, number(ov.get("abnormalTurns")));

        Map<String, Object> fiveMin = service.trends(window, "5m");
        assertEquals("5m", fiveMin.get("granularity"));
        List<Map<String, Object>> buckets = list(fiveMin.get("buckets"));
        assertEquals(2, buckets.size());
        Map<String, Object> b0 = buckets.get(0);
        assertEquals(0L, number(b0.get("bucketStartMs")));
        assertEquals(2L, number(b0.get("totalTurns")));
        assertEquals(1L, number(b0.get("abnormalTurns")));
        assertEquals(0.5, dbl(b0.get("abnormalRate")), 1e-12);
        assertEquals(2L, number(b0.get("ttfrCount")));
        assertEquals(10L, number(b0.get("ttfrP50Ms")));
        assertEquals(30L, number(b0.get("ttfrP95Ms")));
        assertEquals(2L, number(b0.get("ttfaCount")));
        assertEquals(20L, number(b0.get("ttfaP50Ms")));
        assertEquals(40L, number(b0.get("ttfaP95Ms")));
        assertEquals(0L, number(b0.get("failArbiter")));
        assertEquals(1L, number(b0.get("failExecution")));
        assertEquals(0L, number(b0.get("failPlayback")));
        assertEquals(0L, number(b0.get("failTimeout")));
        assertEquals(1L, number(b0.get("routeCloudWon")));
        assertEquals(1L, number(b0.get("routeLocalPriority")));
        assertEquals(0L, number(b0.get("routeFallback")));
        assertEquals(0L, number(b0.get("missingEnd")));
        assertEquals(1L, number(b0.get("lateEventTurns")));
        assertEquals(0L, number(b0.get("badPayloadTurns")));

        Map<String, Object> b1 = buckets.get(1);
        assertEquals(300_000L, number(b1.get("bucketStartMs")));
        assertEquals(3L, number(b1.get("totalTurns")));
        assertEquals(2L, number(b1.get("abnormalTurns")));
        assertEquals(2.0 / 3.0, dbl(b1.get("abnormalRate")), 1e-12);
        assertEquals(1L, number(b1.get("ttfrCount")));
        assertEquals(50L, number(b1.get("ttfrP50Ms")));
        assertEquals(50L, number(b1.get("ttfrP95Ms")));
        assertEquals(2L, number(b1.get("ttfaCount")));
        assertEquals(60L, number(b1.get("ttfaP50Ms")));
        assertEquals(100L, number(b1.get("ttfaP95Ms")));
        assertEquals(1L, number(b1.get("failPlayback")));
        assertEquals(1L, number(b1.get("failTimeout")));
        assertEquals(0L, number(b1.get("routeCloudWon")));
        assertEquals(1L, number(b1.get("routeFallback")));
        assertEquals(2L, number(b1.get("missingEnd")));
        assertEquals(1L, number(b1.get("badPayloadTurns")));
        assertEquals(0L, number(b1.get("lateEventTurns")));

        long bucketSum = buckets.stream().mapToLong(x -> number(x.get("totalTurns"))).sum();
        assertEquals(number(ov.get("totalTurns")), bucketSum);

        // 1h / 1d merge the 5m buckets into UTC-aligned epoch buckets.
        List<Map<String, Object>> hourly = list(service.trends(window, "1h").get("buckets"));
        assertEquals(1, hourly.size());
        Map<String, Object> h = hourly.get(0);
        assertEquals(0L, number(h.get("bucketStartMs")));
        assertEquals(5L, number(h.get("totalTurns")));
        assertEquals(3L, number(h.get("abnormalTurns")));
        assertEquals(3L, number(h.get("ttfrCount")));
        assertEquals(30L, number(h.get("ttfrP50Ms")));
        assertEquals(50L, number(h.get("ttfrP95Ms")));
        assertEquals(4L, number(h.get("ttfaCount")));
        assertEquals(40L, number(h.get("ttfaP50Ms")));
        assertEquals(100L, number(h.get("ttfaP95Ms")));
        assertEquals(1L, number(h.get("failExecution")));
        assertEquals(1L, number(h.get("failPlayback")));
        assertEquals(1L, number(h.get("failTimeout")));
        assertEquals(1L, number(h.get("routeCloudWon")));
        assertEquals(1L, number(h.get("routeLocalPriority")));
        assertEquals(1L, number(h.get("routeFallback")));
        assertEquals(2L, number(h.get("missingEnd")));
        assertEquals(1L, number(h.get("lateEventTurns")));
        assertEquals(1L, number(h.get("badPayloadTurns")));
        List<Map<String, Object>> daily = list(service.trends(window, "1d").get("buckets"));
        assertEquals(1, daily.size());
        assertEquals(0L, number(daily.get(0).get("bucketStartMs")));
        assertEquals(5L, number(daily.get(0).get("totalTurns")));

        // The values above were produced via the rollup path (synced to facts). Corrupting a
        // rollup must not break the sum-to-overview invariant: exact facts win.
        try (Connection c = open(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE v2_metric_rollups_5m SET total_turns = total_turns + 100");
        }
        List<Map<String, Object>> fallback = list(service.trends(window, "5m").get("buckets"));
        assertEquals(2L, number(fallback.get(0).get("totalTurns")));
        assertEquals(3L, number(fallback.get(1).get("totalTurns")));

        // Unaligned start: rollup bucket 0 also contains the excluded fact "a"; the 5m rollup
        // totals therefore disagree with the fact counts and the service falls back to facts.
        TelemetryV2QueryService.Filter unaligned = TelemetryV2QueryService.Filter.of(1_000L, 600_000L);
        Map<String, Object> unalignedOverview = service.overview(unaligned, false);
        assertEquals(4L, number(unalignedOverview.get("totalTurns")));
        List<Map<String, Object>> ub = list(service.trends(unaligned, "5m").get("buckets"));
        assertEquals(2L, ub.size());
        assertEquals(1L, number(ub.get(0).get("totalTurns")));
        assertEquals(3L, number(ub.get(1).get("totalTurns")));
        assertEquals(4L, ub.stream().mapToLong(x -> number(x.get("totalTurns"))).sum());

        // Filter dimensions are applied on the fact side of counts/quantiles as well.
        TelemetryV2QueryService.Filter textOnly = new TelemetryV2QueryService.Filter(0, 600_000L,
                null, null, "text", null, null);
        List<Map<String, Object>> tb = list(service.trends(textOnly, "5m").get("buckets"));
        assertEquals(1, tb.size());
        assertEquals(300_000L, number(tb.get(0).get("bucketStartMs")));
        assertEquals(1L, number(tb.get(0).get("totalTurns")));
        assertEquals(1L, number(tb.get(0).get("ttfaCount")));
        assertEquals(100L, number(tb.get(0).get("ttfaP50Ms")));

        assertThrows(TelemetryV2QueryService.BadRequest.class, () -> service.trends(window, "2m"));
        assertThrows(TelemetryV2QueryService.BadRequest.class, () -> service.trends(window, "1w"));
    }

    // ------------------------------------------------------------------ turns + detail

    @Test
    void turnsSupportCursorPaginationFiltersSearchAndViewerRedaction() throws Exception {
        try (Connection c = open()) {
            createSchema(c);

            Fact t1 = new Fact("t1", 1_000L);
            t1.deviceId = "d1";
            t1.appFlavor = "open";
            t1.appVersion = "1.0";
            t1.entryType = "wake";
            t1.domain = "vehicle";
            t1.operationId = "climate.set";
            t1.ttfrMs = 100L;
            t1.ttfaMs = 200L;
            t1.asrCloud = "hello cloud";
            t1.asrLocal = "hello local";
            insertFact(c, t1);

            Fact t2 = new Fact("t2", 2_000L);
            t2.deviceId = "d1";
            t2.appFlavor = "open";
            t2.appVersion = "1.0";
            t2.entryType = "button";
            t2.domain = "navigation";
            t2.operationId = "nav.plan";
            t2.ttfrMs = 300L;
            t2.ttfaMs = 400L;
            t2.primaryFailure = "execution";
            t2.finalRoute = "local_priority";
            t2.asrLocal = "nav local text";
            insertFact(c, t2);

            Fact t3 = new Fact("t3", 2_000L);
            t3.deviceId = "d2";
            t3.appFlavor = "iflytek";
            t3.appVersion = "2.0";
            t3.entryType = "text";
            t3.domain = "unknown";
            t3.operationId = "weather";
            t3.ttfrMs = 500L;
            t3.ttfaMs = null;
            t3.primaryFailure = "playback";
            t3.finalRoute = "both_failed";
            t3.asrCloud = "cloud only";
            insertFact(c, t3);

            Fact t4 = new Fact("t4", 3_000L);
            t4.deviceId = "d2";
            t4.appFlavor = "iflytek";
            t4.appVersion = "2.0";
            t4.entryType = "wake";
            t4.domain = "news";
            t4.operationId = "news.read";
            t4.ttfrMs = null;
            t4.ttfaMs = 800L;
            t4.finalRoute = "absent";
            t4.latencyState = "missing";
            insertFact(c, t4);

            insertRaw(c, "e1", "t1", "d1", "open", "1.0", "cloud_asr", 100L, 5L, null, null, null,
                    "vehicle", null,
                    "{\"text\":\"top secret\",\"nested\":{\"transcript\":\"inner secret\",\"keep\":\"x\"},"
                            + "\"list\":[{\"llmText\":\"foo\"}],\"number\":5}", 110L);
            insertRaw(c, "e2", "t1", "d1", "open", "1.0", "execute", 50L, null, null, null, null,
                    "vehicle", null, "not-json", 111L);
            insertRaw(c, "e3", "t1", "d1", "open", "1.0", "tts_play_start", 10L, 10L, 30L, "ok", null,
                    "vehicle", null, "[1,2,3]", 112L);
            insertRaw(c, "e4", "t1", "d1", "open", "1.0", "vad", 20L, 5L, null, null, null,
                    "vehicle", null, "{\"result\":\"ok\"}", 113L);

            insertDomainOp(c, "opd1", "t1", "d1", "open", "1.0", "navigation", "plan", "succeeded",
                    210L, 1_500L, 0L);
            insertDomainOp(c, "opd2", "t1", "d1", "open", "1.0", "navigation", "start", "failed",
                    null, 1_600L, 0L);
        }

        TelemetryV2QueryService.Filter window = TelemetryV2QueryService.Filter.of(0, 100_000L);
        TelemetryV2QueryService.TurnsQuery page1 = new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, null, null, 2, null);
        Map<String, Object> r1 = service.turns(page1, false);
        assertEquals(4L, number(r1.get("total")));
        List<Map<String, Object>> items1 = list(r1.get("items"));
        assertEquals(List.of("t4", "t3"), items1.stream().map(x -> x.get("turnId")).toList());
        String cursor = (String) r1.get("nextCursor");
        assertNotNull(cursor);
        assertFalse(cursor.contains("="), "cursor should be unpadded URL-safe base64");
        Map<String, Object> straight = list(service.turns(page1, false).get("items")).get(0);
        assertEquals(41, straight.size());
        assertEquals(false, straight.get("hasLateEvent"));

        TelemetryV2QueryService.TurnsQuery page2 = new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, null, cursor, 2, null);
        Map<String, Object> r2 = service.turns(page2, false);
        assertEquals(4L, number(r2.get("total")), "total ignores cursor but respects other filters");
        List<Map<String, Object>> items2 = list(r2.get("items"));
        assertEquals(List.of("t2", "t1"), items2.stream().map(x -> x.get("turnId")).toList());
        assertNull(r2.get("nextCursor"));
        // Viewer reads (rawAuthorized=false) never expose non-blank transcripts.
        assertEquals("[redacted]", items2.get(0).get("asrLocal"));
        assertNull(items2.get(0).get("asrCloud"));
        assertEquals("[redacted]", items2.get(1).get("asrCloud"));
        assertEquals("[redacted]", items2.get(1).get("asrLocal"));
        assertEquals("nav local text", list(service.turns(page2, true).get("items")).get(0).get("asrLocal"));
        assertEquals("hello cloud", list(service.turns(page2, true).get("items")).get(1).get("asrCloud"));
        // Exactly limit rows with nothing after them => nextCursor null.
        Map<String, Object> exact = service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, null, null, 4, null), false);
        assertEquals(4, list(exact.get("items")).size());
        assertNull(exact.get("nextCursor"));

        // Cursor is opaque URL-safe base64 of "<startEpochMs>|<turnId>".
        String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        assertEquals("2000|t3", decoded); // last item of page 1 (t3 at start 2000)

        // q matches turnId/deviceId/operationId; transcripts only when raw is authorized.
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "nav", null,
                null, null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "d2", null,
                null, null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "t1", null,
                null, null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(0L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "hello", null,
                null, null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "hello", null,
                null, null, null, null, null, null, null, 50, null), true).get("total")));
        assertEquals(0L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "%", null,
                null, null, null, null, null, null, null, 50, null), true).get("total")));
        assertEquals(0L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, "_", null,
                null, null, null, null, null, null, null, 50, null), true).get("total")));

        // failure / route / range / operation / abnormal filters combine with the total.
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                "execution", null, null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, "both_failed", null, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, 300L, null, null, null, null, null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, 300L, null, null, null, null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, 400L, null, null, null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, 400L, null, null, 50, null), false).get("total")));
        assertEquals(1L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, "weather", null, 50, null), false).get("total")));
        assertEquals(2L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, null, null, 50, true), false).get("total")));
        assertEquals(4L, number(service.turns(new TelemetryV2QueryService.TurnsQuery(window, null,
                null, null, null, null, null, null, null, null, 50, false), false).get("total")));
        TelemetryV2QueryService.Filter button = new TelemetryV2QueryService.Filter(0, 100_000L, null,
                null, "button", null, null);
        Map<String, Object> combined = service.turns(new TelemetryV2QueryService.TurnsQuery(button, null,
                "execution", "local_priority", 250L, 350L, 350L, 450L, "nav.plan", null, 50, true), false);
        assertEquals(1L, number(combined.get("total")));
        assertEquals("t2", list(combined.get("items")).get(0).get("turnId"));

        // Invalid cursor / limit are HTTP 400s via BadRequest.
        String badCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("no-separator".getBytes(StandardCharsets.UTF_8));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.turns(new TelemetryV2QueryService.TurnsQuery(window, null, null, null,
                        null, null, null, null, null, "!!!not-base64!!!", 2, null), false));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.turns(new TelemetryV2QueryService.TurnsQuery(window, null, null, null,
                        null, null, null, null, null, badCursor, 2, null), false));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> new TelemetryV2QueryService.TurnsQuery(window, null, null, null, null, null, null,
                        null, null, null, 0, null));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> new TelemetryV2QueryService.TurnsQuery(window, null, null, null, null, null, null,
                        null, null, null, 201, null));

        // detail: raw event ordering, payload redaction, invalid payload tolerance.
        Map<String, Object> viewerDetail = service.detail("t1", true, false);
        assertEquals(List.of("fact", "events", "domainOperations"), new ArrayList<>(viewerDetail.keySet()));
        Map<String, Object> viewerFact = map(viewerDetail.get("fact"));
        assertEquals("[redacted]", viewerFact.get("asrCloud"));
        assertEquals("[redacted]", viewerFact.get("asrLocal"));
        List<Map<String, Object>> events = list(viewerDetail.get("events"));
        assertEquals(List.of("e4", "e1", "e3", "e2"),
                events.stream().map(x -> x.get("eventUid")).toList());
        assertEquals(20, events.get(0).size()); // exact event field set from the contract
        Map<String, Object> payload1 = map(events.get(1).get("payload"));
        assertEquals("[redacted]", payload1.get("text"));
        assertEquals("x", map(payload1.get("nested")).get("keep"));
        assertEquals("[redacted]", map(payload1.get("nested")).get("transcript"));
        assertEquals("[redacted]", map(list(payload1.get("list")).get(0)).get("llmText"));
        assertEquals(5, number(payload1.get("number")));
        assertEquals(Map.of(), events.get(2).get("payload"));
        assertEquals(Map.of(), events.get(3).get("payload"));
        assertEquals(5L, number(events.get(1).get("deviceMonoMs")));
        assertNull(events.get(3).get("deviceMonoMs"));
        assertTrue(events.get(2).get("durationMs") instanceof Number);
        List<Map<String, Object>> ops = list(viewerDetail.get("domainOperations"));
        assertEquals(List.of("opd1", "opd2"), ops.stream().map(x -> x.get("operationUid")).toList());
        assertEquals("plan", ops.get(0).get("operationName"));
        assertNull(ops.get(1).get("durationMs"));

        Map<String, Object> adminDetail = service.detail("t1", true, true);
        Map<String, Object> adminFact = map(adminDetail.get("fact"));
        assertEquals("hello cloud", adminFact.get("asrCloud"));
        assertEquals("hello local", adminFact.get("asrLocal"));
        Map<String, Object> adminPayload = map(list(adminDetail.get("events")).get(1).get("payload"));
        assertEquals("top secret", adminPayload.get("text"));
        assertEquals("inner secret", map(adminPayload.get("nested")).get("transcript"));

        Map<String, Object> metaOnly = service.detail("t1", false, false);
        assertEquals(viewerDetail.get("fact"), metaOnly.get("fact"));
        assertEquals(List.of(), metaOnly.get("events"));
        assertEquals(List.of(), metaOnly.get("domainOperations"));

        assertThrows(TelemetryV2QueryService.NotFound.class, () -> service.detail("missing", true, true));
    }

    // ------------------------------------------------------------------ navigation

    @Test
    void navigationAggregatesAllOperationsOutcomesSamplesRateLimitsAndHandshakes() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            // plan: succeeded + failed + timeout (two of them rate limited via linked raw events)
            insertDomainOp(c, "op1", "turn-1", "d1", "open", "1.0", "navigation", "plan",
                    "succeeded", 210L, 1_000L, 0L);
            insertDomainOp(c, "op2", "turn-2", "d1", "open", "1.0", "navigation", "plan",
                    "failed", 300L, 2_000L, 0L);
            insertDomainOp(c, "op3", "turn-3", "d2", "iflytek", "2.0", "navigation", "plan",
                    "timeout", 400L, 3_000L, 0L);
            // start: handed_off + accepted are success-like
            insertDomainOp(c, "op4", "turn-4", "d2", "iflytek", "2.0", "navigation", "start",
                    "handed_off", null, 4_000L, 0L);
            insertDomainOp(c, "op5", "turn-5", "d1", "open", "1.0", "navigation", "start",
                    "accepted", 50L, 5_000L, 0L);
            // search: failed; turn-1 repeats (distinct sampleTurnIds)
            insertDomainOp(c, "op6", "turn-1", "d1", "open", "1.0", "navigation", "search",
                    "failed", 100L, 6_000L, 0L);
            // stop: rejected
            insertDomainOp(c, "op7", "turn-7", "d2", "iflytek", "2.0", "navigation", "stop",
                    "rejected", 100L, 7_000L, 0L);
            // other domain is excluded from navigation endpoint
            insertDomainOp(c, "veh1", "turn-8", "d1", "open", "1.0", "vehicle", "plan",
                    "failed", 100L, 8_000L, 0L);
            // outside the window
            insertDomainOp(c, "old1", "turn-old", "d1", "open", "1.0", "navigation", "plan",
                    "failed", 100L, 2_000_000L, 0L);

            // raw event with event_uid = operation_uid and payload.rateLimited=true links op2
            insertRaw(c, "op2", "turn-2", "d1", "open", "1.0", "navigation_operation", 2_000L, 10L, 300L,
                    null, null, "navigation", "plan", "{\"rateLimited\":true}", 2_000L);
            // raw event linked by same turn + operation name (uid is not op3) and payload reason=qps
            insertRaw(c, "raw-op3", "turn-3", "d2", "iflytek", "2.0", "navigation_operation", 3_000L,
                    10L, 400L, "failed", "qps_rate_limit", "navigation", "plan",
                    "{\"reason\":\"qps_rate_limit\",\"result\":\"rate_limited\"}", 3_000L);
            // raw event linked by payload.operationUid -> op1 is NOT rate-limited
            insertRaw(c, "raw-op1", "turn-1", "d1", "open", "1.0", "navigation_operation", 1_000L,
                    10L, 210L, "succeeded", null, "navigation", "plan",
                    "{\"operationUid\":\"op1\",\"result\":\"succeeded\"}", 1_000L);

            insertHandshake(c, "hs1", "d1", "open", "1.0", 100L, "{\"protocol\":\"navigation_proposal_v1\"}");
            insertHandshake(c, "hs2", "d1", "open", "1.0", 101L, "{\"protocol\":\"legacy\"}");
            insertHandshake(c, "hs3", "d1", "open", "1.0", 102L,
                    "{\"protocol\":\"navigation_proposal_v1\",\"result\":\"declined\"}");
            insertHandshake(c, "hs4", "d1", "open", "1.0", 103L, "{\"decision\":\"rejected\"}");
            insertHandshake(c, "hs5", "d1", "open", "1.0", 104L, "not-json");
            insertHandshake(c, "hs6", "d1", "open", "1.0", 105L, "{\"result\":\"legacy\"}");
            insertHandshake(c, "hs7", "d2", "iflytek", "2.0", 106L,
                    "{\"protocol\":\"navigation_proposal_v1\"}");
            insertHandshake(c, "hs-old", "d1", "open", "1.0", 2_000_000L,
                    "{\"protocol\":\"navigation_proposal_v1\"}");

            // 25 failed trip_request ops to exercise the 20-sample cap and newest-first order.
            for (int i = 0; i < 25; i++) {
                insertDomainOp(c, "trip" + i, "turn-trip-" + i, "d1", "open", "1.0", "navigation",
                        "trip_request", "failed", (long) i, 100_000L + i, 0L);
            }
        }

        Map<String, Object> nav = service.navigation(TelemetryV2QueryService.Filter.of(0, 1_000_000L));
        assertEquals(0L, number(nav.get("from")));
        List<Map<String, Object>> operations = list(nav.get("operations"));
        assertEquals(13, operations.size());
        for (int i = 0; i < operations.size(); i++) {
            Map<String, Object> op = operations.get(i);
            assertEquals(TelemetrySchemaV2.NAVIGATION_OPERATIONS.get(i), op.get("operation"));
            assertEquals(TelemetrySchemaV2.NAVIGATION_OUTCOMES,
                    new ArrayList<>(map(op.get("outcomes")).keySet()));
        }
        Map<String, Object> plan = operations.get(0);
        assertEquals(3L, number(plan.get("total")));
        assertEquals(1.0 / 3.0, dbl(plan.get("successRate")), 1e-12);
        Map<String, Object> planOutcomes = map(plan.get("outcomes"));
        assertEquals(1L, number(planOutcomes.get("succeeded")));
        assertEquals(1L, number(planOutcomes.get("failed")));
        assertEquals(1L, number(planOutcomes.get("timeout")));
        assertEquals(0L, number(planOutcomes.get("rejected")));
        assertEquals(1L, number(plan.get("failureCount"))); // explicit "failed" outcome only
        assertEquals(1L, number(plan.get("timeoutCount")));
        assertEquals(2L, number(plan.get("rateLimitedCount")));
        assertEquals(300L, number(plan.get("p50Ms")));
        assertEquals(400L, number(plan.get("p95Ms")));
        assertEquals(List.of("op3", "op2"), plan.get("sampleOperationUids"));
        assertEquals(List.of("turn-3", "turn-2"), plan.get("sampleTurnIds"));
        List<Map<String, Object>> planSamples = list(plan.get("samples"));
        assertEquals(2, planSamples.size());
        assertEquals("timeout", planSamples.get(0).get("outcome"));
        assertEquals(400L, number(planSamples.get(0).get("durationMs")));
        assertEquals("failed", planSamples.get(1).get("outcome"));

        Map<String, Object> start = operations.get(1);
        assertEquals(2L, number(start.get("total")));
        assertEquals(1.0, dbl(start.get("successRate")), 1e-12);
        assertEquals(0L, number(start.get("failureCount")));
        assertEquals(0L, number(start.get("rateLimitedCount")));
        assertEquals(50L, number(start.get("p50Ms")));
        assertEquals(50L, number(start.get("p95Ms")));
        assertEquals(List.of(), start.get("samples"));
        assertEquals(List.of(), start.get("sampleTurnIds"));
        assertEquals(List.of(), start.get("sampleOperationUids"));
        assertEquals(1L, number(map(start.get("outcomes")).get("handed_off"))); // handed_off is success-like
        assertEquals(1L, number(map(start.get("outcomes")).get("accepted")));
        Map<String, Object> search = operations.get(3);
        assertEquals(1L, number(search.get("total")));
        assertEquals(List.of("op6"), search.get("sampleOperationUids"));
        Map<String, Object> stop = operations.get(2);
        assertEquals(1L, number(stop.get("total")));
        assertEquals(0L, number(stop.get("failureCount"))); // rejected is non-success for samples, not "failed"
        assertEquals(1L, number(map(stop.get("outcomes")).get("rejected")));
        assertEquals(1, list(stop.get("samples")).size());
        Map<String, Object> trip = operations.get(9);
        assertEquals("trip_request", trip.get("operation"));
        assertEquals(25L, number(trip.get("total")));
        assertEquals(25L, number(trip.get("failureCount")));
        assertEquals(20, list(trip.get("samples")).size());
        assertEquals("trip24", list(trip.get("samples")).get(0).get("operationUid"));
        assertEquals("trip5", list(trip.get("samples")).get(19).get("operationUid"));
        assertEquals(20, list(trip.get("sampleOperationUids")).size());
        assertEquals(20, list(trip.get("sampleTurnIds")).size());

        Map<String, Object> handshakes = map(nav.get("handshakes"));
        assertEquals(2L, number(handshakes.get("navigation_proposal_v1"))); // hs1 + hs7
        assertEquals(3L, number(handshakes.get("legacy"))); // hs2, hs5 (invalid->default), hs6
        assertEquals(2L, number(handshakes.get("declined"))); // hs3, hs4

        // Filters: device/flavor/version.
        Map<String, Object> filtered = service.navigation(0, 1_000_000L, "iflytek", "2.0", "d2");
        List<Map<String, Object>> fops = list(filtered.get("operations"));
        assertEquals(1L, number(fops.get(0).get("total")));
        assertEquals(1L, number(fops.get(1).get("total")));
        assertEquals(1L, number(fops.get(2).get("total")));
        assertEquals(0L, number(fops.get(3).get("total")));
        Map<String, Object> fhs = map(filtered.get("handshakes"));
        assertEquals(1L, number(fhs.get("navigation_proposal_v1")));
        assertEquals(0L, number(fhs.get("legacy")));
        assertEquals(0L, number(fhs.get("declined")));

        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.navigation(-5, 10, null, null, null));
    }

    // ------------------------------------------------------------------ compare

    @Test
    void compareComputesMetricsRowsDeltaDistributionsAndWarnings() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            for (int i = 1; i <= 25; i++) {
                Fact f = new Fact("ow" + i, 1_000L + i);
                f.deviceId = "phone";
                f.appFlavor = "open";
                f.appVersion = "1.0";
                f.entryType = "wake";
                f.ttfrMs = (long) i * 10;
                f.ttfaMs = (long) i * 20;
                f.primaryFailure = i == 1 ? "execution" : "none";
                f.finalRoute = i <= 3 ? "local_priority" : "cloud_won";
                f.ttsCacheState = i <= 6 ? "hit" : (i <= 10 ? "miss" : "absent");
                insertFact(c, f);
            }
            for (int i = 1; i <= 3; i++) {
                Fact f = new Fact("ob" + i, 2_000L + i);
                f.deviceId = "tablet";
                f.appFlavor = "open";
                f.appVersion = "1.0";
                f.entryType = "button";
                f.ttfrMs = 1_000L + i;
                f.ttfaMs = 2_000L + i;
                f.ttsCacheState = "hit";
                insertFact(c, f);
            }
            for (int i = 1; i <= 22; i++) {
                Fact f = new Fact("if" + i, 3_000L + i);
                f.deviceId = "phone";
                f.appFlavor = "iflytek";
                f.appVersion = "1.0";
                f.entryType = "wake";
                f.ttfrMs = (long) i * 20;
                f.ttfaMs = (long) i * 30;
                f.primaryFailure = i == 1 ? "playback" : "none";
                f.finalRoute = i <= 2 ? "local_priority" : "cloud_won";
                f.ttsCacheState = i <= 5 ? "hit" : (i <= 10 ? "miss" : "absent");
                insertFact(c, f);
            }
        }

        Map<String, Object> cmp = service.compare(0, 1_000_000L, "flavor:open", "flavor:iflytek");
        assertEquals(0L, number(cmp.get("from")));
        Map<String, Object> left = map(cmp.get("left"));
        Map<String, Object> right = map(cmp.get("right"));
        assertEquals("flavor:open", left.get("spec"));
        assertEquals("flavor:iflytek", right.get("spec"));
        assertEquals(28L, number(left.get("n")));
        assertEquals(22L, number(right.get("n")));

        Map<String, Object> lm = map(left.get("metrics"));
        Map<String, Object> rm = map(right.get("metrics"));
        assertEquals(List.of("totalTurns", "abnormalTurns", "abnormalRate", "ttfrN", "ttfrP50Ms",
                "ttfrP95Ms", "ttfaN", "ttfaP50Ms", "ttfaP95Ms", "localDirectRate", "cacheHitRate"),
                new ArrayList<>(lm.keySet()));
        assertEquals(28L, number(lm.get("totalTurns")));
        assertEquals(1L, number(lm.get("abnormalTurns")));
        assertEquals(1.0 / 28.0, dbl(lm.get("abnormalRate")), 1e-12);
        assertEquals(28L, number(lm.get("ttfrN")));
        assertEquals(140L, number(lm.get("ttfrP50Ms")));
        assertEquals(1002L, number(lm.get("ttfrP95Ms")));
        assertEquals(28L, number(lm.get("ttfaN")));
        assertEquals(280L, number(lm.get("ttfaP50Ms")));
        assertEquals(2002L, number(lm.get("ttfaP95Ms")));
        assertEquals(3.0 / 28.0, dbl(lm.get("localDirectRate")), 1e-12);
        assertEquals(9.0 / 13.0, dbl(lm.get("cacheHitRate")), 1e-12);

        assertEquals(22L, number(rm.get("totalTurns")));
        assertEquals(1L, number(rm.get("abnormalTurns")));
        assertEquals(1.0 / 22.0, dbl(rm.get("abnormalRate")), 1e-12);
        assertEquals(22L, number(rm.get("ttfrN")));
        assertEquals(220L, number(rm.get("ttfrP50Ms")));
        assertEquals(420L, number(rm.get("ttfrP95Ms")));
        assertEquals(22L, number(rm.get("ttfaN")));
        assertEquals(330L, number(rm.get("ttfaP50Ms")));
        assertEquals(630L, number(rm.get("ttfaP95Ms")));
        assertEquals(2.0 / 22.0, dbl(rm.get("localDirectRate")), 1e-12);
        assertEquals(0.5, dbl(rm.get("cacheHitRate")), 1e-12);

        List<Map<String, Object>> rows = list(cmp.get("rows"));
        assertEquals(List.of("abnormalRate", "ttfrP50Ms", "ttfrP95Ms", "ttfaP50Ms", "ttfaP95Ms",
                "localDirectRate", "cacheHitRate"), rows.stream().map(x -> x.get("key")).toList());
        assertEquals("明确异常率", rows.get(0).get("label"));
        assertEquals("首反馈 P50", rows.get(1).get("label"));
        assertEquals("首反馈 P95", rows.get(2).get("label"));
        assertEquals("首音 P50", rows.get(3).get("label"));
        assertEquals("首音 P95", rows.get(4).get("label"));
        assertEquals("本地直出率", rows.get(5).get("label"));
        assertEquals("缓存命中率", rows.get(6).get("label"));
        assertEquals(1.0 / 28.0, dbl(rows.get(0).get("left")), 1e-12);
        assertEquals(1.0 / 22.0, dbl(rows.get(0).get("right")), 1e-12);
        assertEquals(1.0 / 28.0 - 1.0 / 22.0, dbl(rows.get(0).get("delta")), 1e-12);
        assertEquals(28L, number(rows.get(0).get("leftN")));
        assertEquals(22L, number(rows.get(0).get("rightN")));
        assertEquals(140L, number(rows.get(1).get("left")));
        assertEquals(-80L, number(rows.get(1).get("delta")));
        assertEquals(28L, number(rows.get(1).get("leftN")));
        assertEquals(22L, number(rows.get(1).get("rightN")));
        assertEquals(582L, number(rows.get(2).get("delta")));
        assertEquals(-50L, number(rows.get(3).get("delta")));
        assertEquals(1372L, number(rows.get(4).get("delta")));
        assertEquals(3.0 / 28.0 - 2.0 / 22.0, dbl(rows.get(5).get("delta")), 1e-12);
        assertEquals(28L, number(rows.get(5).get("leftN")));
        assertEquals(22L, number(rows.get(5).get("rightN")));
        assertEquals(13L, number(rows.get(6).get("leftN")));
        assertEquals(10L, number(rows.get(6).get("rightN")));
        assertEquals(9.0 / 13.0 - 0.5, dbl(rows.get(6).get("delta")), 1e-12);

        Map<String, Object> comparability = map(cmp.get("comparability"));
        assertEquals(true, comparability.get("comparable"));
        assertEquals(List.of(), comparability.get("warnings"));
        Map<String, Object> ld = map(comparability.get("leftDistribution"));
        Map<String, Object> rd = map(comparability.get("rightDistribution"));
        assertEquals(25L, number(map(ld.get("entry")).get("wake")));
        assertEquals(3L, number(map(ld.get("entry")).get("button")));
        assertEquals(25L, number(map(ld.get("device")).get("phone")));
        assertEquals(3L, number(map(ld.get("device")).get("tablet")));
        assertEquals(22L, number(map(rd.get("entry")).get("wake")));
        assertEquals(22L, number(map(rd.get("device")).get("phone")));

        // "=" separator also parses, and spec echoes the original text.
        Map<String, Object> eq = service.compare(0, 1_000_000L, "flavor=open", "flavor:iflytek");
        assertEquals("flavor=open", map(eq.get("left")).get("spec"));
        assertEquals(28L, number(map(eq.get("left")).get("n")));

        // Small samples and stratum imbalance both flag comparability.
        Map<String, Object> warned = service.compare(0, 1_000_000L, "entry:button", "entry:wake");
        Map<String, Object> wc = map(warned.get("comparability"));
        assertEquals(false, wc.get("comparable"));
        List<?> warnings = list(wc.get("warnings"));
        assertEquals(2, warnings.size());
        assertTrue(String.valueOf(warnings.get(0)).contains("n<20"));
        assertEquals("样本分层不可比，仅供描述性参考", warnings.get(1));
        assertEquals(3L, number(map(warned.get("left")).get("n")));
        assertEquals(47L, number(map(warned.get("right")).get("n")));

        // Invalid slices and windows are rejected.
        for (String bad : List.of("flavor", "flavor:", ":open", "bogus:x", "flavor:windows", "entry:nope")) {
            assertThrows(TelemetryV2QueryService.BadRequest.class,
                    () -> service.compare(0, 1_000_000L, bad, "flavor:iflytek"), bad);
        }
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.compare(0, 1_000_000L, "flavor:open", "flavor:iflytek:nonsense"));
        assertThrows(TelemetryV2QueryService.BadRequest.class,
                () -> service.compare(-1, 1_000_000L, "flavor:open", "flavor:iflytek"));
    }

    // ------------------------------------------------------------------ live publisher

    @Test
    void publishTurnIdsLoadsFactsAndPushesRedactedSummariesToMatchingSubscribers() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            Fact t1 = new Fact("live-1", 5_000L);
            t1.deviceId = "d1";
            t1.asrCloud = "secret transcript";
            insertFact(c, t1);
            Fact t2 = new Fact("live-2", 6_000L);
            t2.deviceId = "d2";
            insertFact(c, t2);
        }
        CapturingEmitter viewer = new CapturingEmitter();
        broker.register(viewer, "d1", "open", List.of(), false);
        new CommittedTurnPublisher(service, broker).publishTurnIds(List.of("live-1", "live-1", "missing"));
        org.awaitility.Awaitility.await().untilAsserted(() -> assertEquals(1, viewer.events.size()));
        String event = viewer.events.get(0);
        assertTrue(event.contains("event:turn"), event);
        assertTrue(event.contains("\"turnId\":\"live-1\""), event);
        assertTrue(event.contains("\"asrCloud\":\"[redacted]\""), event);
        assertFalse(event.contains("secret transcript"), event);

        CapturingEmitter admin = new CapturingEmitter();
        broker.register(admin, null, null, List.of(), true);
        new CommittedTurnPublisher(service, broker).publishTurnIds(List.of("live-1", "live-2"));
        org.awaitility.Awaitility.await().untilAsserted(() -> assertEquals(2, admin.events.size()));
        // Facts are emitted in start DESC, turn_id DESC order: live-2 (start 6000) then live-1.
        assertTrue(admin.events.get(0).contains("\"turnId\":\"live-2\""), admin.events.get(0));
        assertTrue(admin.events.get(1).contains("\"turnId\":\"live-1\""), admin.events.get(1));
        assertTrue(admin.events.get(1).contains("secret transcript"), admin.events.get(1));

        // A missing schema makes publish a silent no-op rather than failing the ingest thread.
        TelemetryProperties noDb = new TelemetryProperties(true, tmp.resolve("missing.db").toString(),
                tmp.resolve("audio2").toString(), 7, "", "", false, 1L << 30, "", true, true);
        LiveTailBroker otherBroker = new LiveTailBroker();
        try {
            TelemetryV2QueryService other = new TelemetryV2QueryService(noDb);
            new CommittedTurnPublisher(other, otherBroker).publishTurnIds(List.of("x"));
            assertEquals(List.of(), other.recentLiveTurns(null, null));
        } finally {
            otherBroker.close();
        }
    }

    @Test
    void recentLiveTurnsReturnsAtMostTwentyNewestMatchingFacts() throws Exception {
        try (Connection c = open()) {
            createSchema(c);
            for (int i = 0; i < 25; i++) {
                Fact f = new Fact("r" + i, 10_000L + i);
                f.deviceId = i % 2 == 0 ? "d1" : "d2";
                f.appFlavor = i % 2 == 0 ? "open" : "iflytek";
                insertFact(c, f);
            }
        }
        List<Map<String, Object>> all = service.recentLiveTurns(null, null);
        assertEquals(20, all.size());
        assertEquals("r24", all.get(0).get("turnId"));
        assertEquals("r5", all.get(19).get("turnId"));
        List<Map<String, Object>> d1 = service.recentLiveTurns("d1", null);
        assertTrue(d1.stream().allMatch(x -> "d1".equals(x.get("deviceId"))));
        assertEquals("r24", d1.get(0).get("turnId"));
        assertEquals(13, d1.size()); // even indices 0..24
        List<Map<String, Object>> open = service.recentLiveTurns(null, "open");
        assertEquals(13, open.size());
        List<Map<String, Object>> both = service.recentLiveTurns("d2", "iflytek");
        assertEquals(12, both.size());
        assertEquals("r23", both.get(0).get("turnId"));
    }

    // ------------------------------------------------------------------ schema / seed helpers

    private Connection open() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + db);
    }

    private static void createSchema(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_sessions (session_id TEXT PRIMARY KEY, "
                    + "device_id TEXT NOT NULL DEFAULT '', device_model TEXT NOT NULL DEFAULT '', "
                    + "app_flavor TEXT NOT NULL DEFAULT 'unknown', app_version TEXT NOT NULL DEFAULT '', "
                    + "config_version TEXT NOT NULL DEFAULT '', network_type TEXT NOT NULL DEFAULT 'unknown', "
                    + "connected_ms INTEGER, last_active_ms INTEGER NOT NULL, reconnect_count INTEGER NOT NULL DEFAULT 0, "
                    + "clock_offset_ms INTEGER, rtt_ms INTEGER)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_raw_events (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "event_uid TEXT NOT NULL UNIQUE, turn_id TEXT, session_id TEXT NOT NULL DEFAULT '', "
                    + "device_id TEXT NOT NULL DEFAULT '', device_model TEXT NOT NULL DEFAULT '', "
                    + "app_flavor TEXT NOT NULL DEFAULT 'unknown', app_version TEXT NOT NULL DEFAULT '', "
                    + "config_version TEXT NOT NULL DEFAULT '', span_id TEXT, parent_span_id TEXT, "
                    + "emitter TEXT NOT NULL, stage TEXT NOT NULL, phase TEXT NOT NULL DEFAULT 'point', "
                    + "event_epoch_ms INTEGER NOT NULL, device_mono_ms INTEGER, duration_ms INTEGER, "
                    + "level TEXT NOT NULL DEFAULT 'info', result TEXT, reason TEXT, domain TEXT, "
                    + "operation_id TEXT, payload_json TEXT, received_ms INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_turn_facts (turn_id TEXT PRIMARY KEY, "
                    + "session_id TEXT NOT NULL DEFAULT '', device_id TEXT NOT NULL DEFAULT '', "
                    + "device_model TEXT NOT NULL DEFAULT '', app_flavor TEXT NOT NULL DEFAULT 'unknown', "
                    + "app_version TEXT NOT NULL DEFAULT '', config_version TEXT NOT NULL DEFAULT '', "
                    + "entry_type TEXT NOT NULL DEFAULT 'unknown', domain TEXT NOT NULL DEFAULT 'unknown', "
                    + "operation_id TEXT NOT NULL DEFAULT '', start_epoch_ms INTEGER NOT NULL, end_epoch_ms INTEGER, "
                    + "bucket_5m INTEGER NOT NULL, arbiter_state TEXT NOT NULL DEFAULT 'absent', "
                    + "execution_state TEXT NOT NULL DEFAULT 'absent', playback_state TEXT NOT NULL DEFAULT 'absent', "
                    + "primary_failure TEXT NOT NULL DEFAULT 'none', final_route TEXT NOT NULL DEFAULT 'absent', "
                    + "cloud_route TEXT NOT NULL DEFAULT 'absent', tts_cache_state TEXT NOT NULL DEFAULT 'absent', "
                    + "barge_in_type TEXT NOT NULL DEFAULT 'none', ttfr_ms INTEGER, ttfa_ms INTEGER, "
                    + "local_nlu_ms INTEGER, cloud_asr_ms INTEGER, llm_total_ms INTEGER, llm_ttft_ms INTEGER, "
                    + "arbiter_wait_ms INTEGER, tts_synth_ms INTEGER, tts_startup_ms INTEGER, "
                    + "latency_state TEXT NOT NULL DEFAULT 'missing', has_late_event INTEGER NOT NULL DEFAULT 0, "
                    + "has_bad_payload INTEGER NOT NULL DEFAULT 0, has_conflict INTEGER NOT NULL DEFAULT 0, "
                    + "clock_skew_ms INTEGER, asr_cloud TEXT, asr_local TEXT, audio_path TEXT, "
                    + "revision INTEGER NOT NULL DEFAULT 1, created_ms INTEGER NOT NULL, updated_ms INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_domain_operations (operation_uid TEXT PRIMARY KEY, "
                    + "turn_id TEXT, device_id TEXT NOT NULL DEFAULT '', app_flavor TEXT NOT NULL DEFAULT 'unknown', "
                    + "app_version TEXT NOT NULL DEFAULT '', domain TEXT NOT NULL, operation_name TEXT NOT NULL, "
                    + "outcome TEXT NOT NULL, duration_ms INTEGER, finished_epoch_ms INTEGER NOT NULL, "
                    + "created_ms INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_metric_rollups_5m (bucket_5m INTEGER NOT NULL, "
                    + "device_id TEXT NOT NULL, app_flavor TEXT NOT NULL, app_version TEXT NOT NULL, "
                    + "entry_type TEXT NOT NULL, domain TEXT NOT NULL, total_turns INTEGER NOT NULL DEFAULT 0, "
                    + "abnormal_turns INTEGER NOT NULL DEFAULT 0, fail_arbiter INTEGER NOT NULL DEFAULT 0, "
                    + "fail_execution INTEGER NOT NULL DEFAULT 0, fail_playback INTEGER NOT NULL DEFAULT 0, "
                    + "fail_timeout INTEGER NOT NULL DEFAULT 0, route_cloud_won INTEGER NOT NULL DEFAULT 0, "
                    + "route_local_prio INTEGER NOT NULL DEFAULT 0, route_fallback INTEGER NOT NULL DEFAULT 0, "
                    + "tts_cache_hit INTEGER NOT NULL DEFAULT 0, tts_cache_miss INTEGER NOT NULL DEFAULT 0, "
                    + "missing_end INTEGER NOT NULL DEFAULT 0, late_event_turns INTEGER NOT NULL DEFAULT 0, "
                    + "bad_payload_turns INTEGER NOT NULL DEFAULT 0, ttfr_sum_ms INTEGER NOT NULL DEFAULT 0, "
                    + "ttfr_valid_count INTEGER NOT NULL DEFAULT 0, ttfa_sum_ms INTEGER NOT NULL DEFAULT 0, "
                    + "ttfa_valid_count INTEGER NOT NULL DEFAULT 0, "
                    + "PRIMARY KEY (bucket_5m, device_id, app_flavor, app_version, entry_type, domain))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS v2_device_ingest_health (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "device_id TEXT NOT NULL, app_flavor TEXT NOT NULL, bucket_5m INTEGER NOT NULL, "
                    + "seq_delta INTEGER NOT NULL DEFAULT 0, dropped_json INTEGER NOT NULL DEFAULT 0, "
                    + "dropped_audio INTEGER NOT NULL DEFAULT 0, received_ms INTEGER NOT NULL)");
        }
    }

    private static void syncRollups(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO v2_metric_rollups_5m (bucket_5m, device_id, app_flavor, app_version, "
                    + "entry_type, domain, total_turns, abnormal_turns, fail_arbiter, fail_execution, "
                    + "fail_playback, fail_timeout, route_cloud_won, route_local_prio, route_fallback, "
                    + "tts_cache_hit, tts_cache_miss, missing_end, late_event_turns, bad_payload_turns, "
                    + "ttfr_sum_ms, ttfr_valid_count, ttfa_sum_ms, ttfa_valid_count) "
                    + "SELECT bucket_5m, device_id, app_flavor, app_version, entry_type, domain, COUNT(*), "
                    + "SUM(CASE WHEN primary_failure <> 'none' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN primary_failure = 'arbiter' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN primary_failure = 'execution' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN primary_failure = 'playback' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN primary_failure = 'timeout' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN final_route = 'cloud_won' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN final_route = 'local_priority' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN final_route IN ('local_fallback_timeout','local_fallback_offline') THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN tts_cache_state = 'hit' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN tts_cache_state = 'miss' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN end_epoch_ms IS NULL THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN has_late_event <> 0 THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN has_bad_payload <> 0 THEN 1 ELSE 0 END), 0, 0, 0, 0 "
                    + "FROM v2_turn_facts GROUP BY bucket_5m, device_id, app_flavor, app_version, entry_type, domain");
        }
    }

    private static final String FACT_INSERT = "INSERT INTO v2_turn_facts (turn_id, session_id, device_id, "
            + "device_model, app_flavor, app_version, config_version, entry_type, domain, operation_id, "
            + "start_epoch_ms, end_epoch_ms, bucket_5m, arbiter_state, execution_state, playback_state, "
            + "primary_failure, final_route, cloud_route, tts_cache_state, barge_in_type, ttfr_ms, ttfa_ms, "
            + "local_nlu_ms, cloud_asr_ms, llm_total_ms, llm_ttft_ms, arbiter_wait_ms, tts_synth_ms, "
            + "tts_startup_ms, latency_state, has_late_event, has_bad_payload, has_conflict, clock_skew_ms, "
            + "asr_cloud, asr_local, audio_path, revision, created_ms, updated_ms) VALUES ("
            + "?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private static void insertFact(Connection c, Fact f) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(FACT_INSERT)) {
            ps.setString(1, f.turnId);
            ps.setString(2, f.sessionId);
            ps.setString(3, f.deviceId);
            ps.setString(4, f.deviceModel);
            ps.setString(5, f.appFlavor);
            ps.setString(6, f.appVersion);
            ps.setString(7, f.configVersion);
            ps.setString(8, f.entryType);
            ps.setString(9, f.domain);
            ps.setString(10, f.operationId);
            ps.setLong(11, f.startEpochMs);
            setNullableLong(ps, 12, f.endEpochMs);
            ps.setLong(13, (f.startEpochMs / 300_000L) * 300_000L);
            ps.setString(14, f.arbiterState);
            ps.setString(15, f.executionState);
            ps.setString(16, f.playbackState);
            ps.setString(17, f.primaryFailure);
            ps.setString(18, f.finalRoute);
            ps.setString(19, f.cloudRoute);
            ps.setString(20, f.ttsCacheState);
            ps.setString(21, f.bargeInType);
            setNullableLong(ps, 22, f.ttfrMs);
            setNullableLong(ps, 23, f.ttfaMs);
            setNullableLong(ps, 24, f.localNluMs);
            setNullableLong(ps, 25, f.cloudAsrMs);
            setNullableLong(ps, 26, f.llmTotalMs);
            setNullableLong(ps, 27, f.llmTtftMs);
            setNullableLong(ps, 28, f.arbiterWaitMs);
            setNullableLong(ps, 29, f.ttsSynthMs);
            setNullableLong(ps, 30, f.ttsStartupMs);
            ps.setString(31, f.latencyState);
            ps.setInt(32, f.hasLateEvent);
            ps.setInt(33, f.hasBadPayload);
            ps.setInt(34, f.hasConflict);
            setNullableLong(ps, 35, f.clockSkewMs);
            ps.setString(36, f.asrCloud);
            ps.setString(37, f.asrLocal);
            ps.setString(38, f.audioPath);
            ps.setLong(39, f.revision);
            ps.setLong(40, f.createdMs);
            ps.setLong(41, f.updatedMs);
            ps.executeUpdate();
        }
    }

    private static void insertRaw(Connection c, String eventUid, String turnId, String deviceId,
                                  String appFlavor, String appVersion, String stage, long eventEpochMs,
                                  Long deviceMonoMs, Long durationMs, String result, String reason,
                                  String domain, String operationId, String payloadJson, long receivedMs)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO v2_raw_events(event_uid, turn_id, "
                + "session_id, device_id, device_model, app_flavor, app_version, config_version, emitter, stage, "
                + "phase, event_epoch_ms, device_mono_ms, duration_ms, level, result, reason, domain, "
                + "operation_id, payload_json, received_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, eventUid);
            ps.setString(2, turnId);
            ps.setString(3, "");
            ps.setString(4, deviceId);
            ps.setString(5, "Xiaomi 14");
            ps.setString(6, appFlavor);
            ps.setString(7, appVersion);
            ps.setString(8, "cfg");
            ps.setString(9, "client");
            ps.setString(10, stage);
            ps.setString(11, "point");
            ps.setLong(12, eventEpochMs);
            setNullableLong(ps, 13, deviceMonoMs);
            setNullableLong(ps, 14, durationMs);
            ps.setString(15, "info");
            ps.setString(16, result);
            ps.setString(17, reason);
            ps.setString(18, domain);
            ps.setString(19, operationId);
            ps.setString(20, payloadJson);
            ps.setLong(21, receivedMs);
            ps.executeUpdate();
        }
    }

    private static void insertHandshake(Connection c, String eventUid, String deviceId, String appFlavor,
                                        String appVersion, long eventEpochMs, String payloadJson)
            throws SQLException {
        insertRaw(c, eventUid, null, deviceId, appFlavor, appVersion, "navigation_handshake", eventEpochMs,
                1L, null, null, null, "navigation", null, payloadJson, eventEpochMs);
    }

    private static void insertDomainOp(Connection c, String uid, String turnId, String deviceId,
                                       String flavor, String version, String domain, String operation,
                                       String outcome, Long durationMs, long finishedEpochMs, long createdMs)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO v2_domain_operations(operation_uid, "
                + "turn_id, device_id, app_flavor, app_version, domain, operation_name, outcome, duration_ms, "
                + "finished_epoch_ms, created_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, uid);
            ps.setString(2, turnId);
            ps.setString(3, deviceId);
            ps.setString(4, flavor);
            ps.setString(5, version);
            ps.setString(6, domain);
            ps.setString(7, operation);
            ps.setString(8, outcome);
            setNullableLong(ps, 9, durationMs);
            ps.setLong(10, finishedEpochMs);
            ps.setLong(11, createdMs);
            ps.executeUpdate();
        }
    }

    private static void health(PreparedStatement ps, String deviceId, String flavor, long bucket5m,
                               long seqDelta, long droppedJson, long droppedAudio) throws SQLException {
        ps.setString(1, deviceId);
        ps.setString(2, flavor);
        ps.setLong(3, bucket5m);
        ps.setLong(4, seqDelta);
        ps.setLong(5, droppedJson);
        ps.setLong(6, droppedAudio);
        ps.setLong(7, bucket5m);
        ps.executeUpdate();
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) ps.setNull(index, Types.INTEGER);
        else ps.setLong(index, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        assertNotNull(value, "expected an object but was null");
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        assertNotNull(value, "expected an array but was null");
        return (List<Map<String, Object>>) value;
    }

    private static long number(Object value) {
        assertNotNull(value, "expected a number but was null");
        return ((Number) value).longValue();
    }

    private static double dbl(Object value) {
        assertNotNull(value, "expected a number but was null");
        return ((Number) value).doubleValue();
    }

    private static final class Fact {
        String turnId;
        String sessionId = "s1";
        String deviceId = "d1";
        String deviceModel = "Xiaomi 14";
        String appFlavor = "open";
        String appVersion = "1.5.0";
        String configVersion = "cfg";
        String entryType = "wake";
        String domain = "vehicle";
        String operationId = "climate.set";
        long startEpochMs;
        Long endEpochMs;
        String arbiterState = "routed";
        String executionState = "applied";
        String playbackState = "completed";
        String primaryFailure = "none";
        String finalRoute = "cloud_won";
        String cloudRoute = "llm";
        String ttsCacheState = "hit";
        String bargeInType = "none";
        Long ttfrMs = 420L;
        Long ttfaMs = 590L;
        Long localNluMs = 110L;
        Long cloudAsrMs = 340L;
        Long llmTotalMs = 780L;
        Long llmTtftMs = 180L;
        Long arbiterWaitMs = 410L;
        Long ttsSynthMs = null;
        Long ttsStartupMs = 170L;
        String latencyState = "valid";
        int hasLateEvent;
        int hasBadPayload;
        int hasConflict;
        Long clockSkewMs = 12L;
        String asrCloud;
        String asrLocal;
        String audioPath;
        long revision = 1;
        long createdMs;
        long updatedMs;

        Fact(String turnId, long startEpochMs) {
            this.turnId = turnId;
            this.startEpochMs = startEpochMs;
            this.endEpochMs = startEpochMs + 1_000L;
        }
    }

    /** Minimal SseEmitter subclass that captures the rendered SSE event text. */
    private static final class CapturingEmitter extends SseEmitter {
        final List<String> events = new CopyOnWriteArrayList<>();

        CapturingEmitter() {
            super(0L);
        }

        @Override
        public synchronized void send(SseEventBuilder builder) throws IOException {
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType part : builder.build()) {
                sb.append(part.getData());
            }
            events.add(sb.toString());
        }
    }
}
