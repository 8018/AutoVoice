package com.autovoice.server.telemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-shape tests for TelemetryV2QueryController using standalone MockMvc and a real query
 * service over a temporary SQLite database (no Spring context, no engine dependency).
 */
class TelemetryV2QueryControllerTest {

    private static final String BASE = "/api/v2/telemetry";
    private static final String ROLE = TelemetryAuthInterceptor.ROLE_ATTRIBUTE;

    @TempDir
    Path tmp;
    private String db;
    private TelemetryProperties props;
    private LiveTailBroker broker;
    private TelemetryV2QueryService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        db = tmp.resolve("telemetry.db").toString();
        props = props(true);
        broker = new LiveTailBroker();
        service = new TelemetryV2QueryService(props, new ObjectMapper(),
                Clock.fixed(Instant.ofEpochMilli(1234L), ZoneOffset.UTC));
        mvc = MockMvcBuilders.standaloneSetup(new TelemetryV2QueryController(service, broker, props)).build();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement s = c.createStatement()) {
            createFactsTable(s);
            s.executeUpdate("INSERT INTO v2_turn_facts (turn_id, device_id, app_flavor, app_version, "
                    + "entry_type, domain, operation_id, start_epoch_ms, end_epoch_ms, bucket_5m, "
                    + "latency_state, asr_cloud, asr_local, created_ms, updated_ms) VALUES "
                    + "('t1','d1','open','1.5.0','wake','vehicle','climate.set',1000,2000,900000,"
                    + "'valid','raw cloud secret','raw local secret',0,0)");
        }
    }

    @AfterEach
    void tearDown() {
        broker.close();
    }

    private TelemetryProperties props(boolean transcripts) {
        return new TelemetryProperties(true, db, tmp.resolve("audio").toString(), 7,
                "", "", false, 1L << 30, "", true, transcripts);
    }

    private static void createFactsTable(Statement s) throws Exception {
        s.executeUpdate("CREATE TABLE v2_turn_facts (turn_id TEXT PRIMARY KEY, "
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
    }

    private static String overviewUrl() {
        return BASE + "/overview?from=0&to=100000";
    }

    // ------------------------------------------------------------------ JSON + validation

    @Test
    void overviewAndTrendsReturnContractJsonAndValidateParameters() throws Exception {
        mvc.perform(get(BASE + "/overview").param("from", "0").param("to", "100000"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.from").value(0))
                .andExpect(jsonPath("$.to").value(100000))
                .andExpect(jsonPath("$.asOfMs").value(1234))
                .andExpect(jsonPath("$.metricVersion").value("v2"))
                .andExpect(jsonPath("$.totalTurns").value(1))
                .andExpect(jsonPath("$.abnormalTurns").value(0))
                .andExpect(jsonPath("$.abnormalRate").value(0.0))
                .andExpect(jsonPath("$.failureBreakdown.arbiter").value(0))
                .andExpect(jsonPath("$.latency.ttfr.count").value(0))
                .andExpect(jsonPath("$.latency.ttfr.p50Ms").value(nullValue()))
                .andExpect(jsonPath("$.latency.ttfr.invalidCount").value(0))
                .andExpect(jsonPath("$.latency.localNluMs.invalidCount").doesNotExist())
                .andExpect(jsonPath("$.cache.hitRate").value(nullValue()))
                .andExpect(jsonPath("$.domains.vehicle.total").value(1))
                .andExpect(jsonPath("$.availableFilters.devices[0]").value("d1"))
                .andExpect(jsonPath("$.availableFilters.versions[0]").value("1.5.0"))
                .andExpect(jsonPath("$.availableFilters.flavors[0]").value("open"))
                .andExpect(jsonPath("$.comparison").value(nullValue()));

        mvc.perform(get(BASE + "/overview").param("from", "0").param("to", "100000")
                        .param("comparePrev", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.comparison.previousTotalTurns").value(0))
                .andExpect(jsonPath("$.comparison.previousAbnormalRate").value(nullValue()))
                .andExpect(jsonPath("$.comparison.abnormalRateDelta").value(nullValue()))
                .andExpect(jsonPath("$.comparison.currentTtfrP95Ms").value(nullValue()));

        mvc.perform(get(BASE + "/trends").param("from", "0").param("to", "100000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.granularity").value("5m"))
                .andExpect(jsonPath("$.buckets[0].bucketStartMs").value(0))
                .andExpect(jsonPath("$.buckets[0].totalTurns").value(1))
                .andExpect(jsonPath("$.buckets[0].abnormalRate").value(0.0))
                .andExpect(jsonPath("$.buckets[0].ttfrCount").value(0))
                .andExpect(jsonPath("$.buckets[0].ttfrP50Ms").value(nullValue()));
        mvc.perform(get(BASE + "/trends").param("from", "0").param("to", "100000")
                        .param("granularity", "1h"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.granularity").value("1h"))
                .andExpect(jsonPath("$.buckets[0].totalTurns").value(1));

        // Domain endpoint works even when ops/raw tables are absent (empty-shaped).
        mvc.perform(get(BASE + "/domains/navigation").param("from", "0").param("to", "100000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operations.length()").value(13))
                .andExpect(jsonPath("$.operations[0].operation").value("plan"))
                .andExpect(jsonPath("$.operations[0].total").value(0))
                .andExpect(jsonPath("$.operations[0].successRate").value(nullValue()))
                .andExpect(jsonPath("$.handshakes.navigation_proposal_v1").value(0))
                .andExpect(jsonPath("$.handshakes.legacy").value(0))
                .andExpect(jsonPath("$.handshakes.declined").value(0));

        // Window validation -> 400 with the consistent {error,message} shape.
        for (String query : new String[]{
                "/overview?from=-1&to=10", "/overview?from=10&to=10",
                "/overview?from=0&to=604800001", "/overview?from=abc&to=10", "/overview?from=0",
                "/overview?to=10", "/trends?from=-1&to=10", "/turns?from=1&to=1",
                "/domains/navigation?from=0&to=999999999"}) {
            mvc.perform(get(BASE + query))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Content-Type", containsString("application/json")))
                    .andExpect(jsonPath("$.error").value("bad_request"))
                    .andExpect(jsonPath("$.message").exists());
        }
        mvc.perform(get(BASE + "/trends").param("from", "0").param("to", "100000")
                        .param("granularity", "2m"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));
    }

    @Test
    void turnsAndDetailValidateCursorLimitSpecsAndExposeRoleBasedTranscripts() throws Exception {
        String turns = BASE + "/turns?from=0&to=100000";
        mvc.perform(get(turns))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()))
                .andExpect(jsonPath("$.items[0].turnId").value("t1"))
                .andExpect(jsonPath("$.items[0].asrCloud").value("[redacted]"))
                .andExpect(jsonPath("$.items[0].asrLocal").value("[redacted]"))
                .andExpect(jsonPath("$.items[0].ttfrMs").value(nullValue()));

        mvc.perform(get(turns).requestAttr(ROLE, "viewer"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].asrCloud").value("[redacted]"));
        mvc.perform(get(turns).requestAttr(ROLE, "ingest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].asrCloud").value("[redacted]"));
        mvc.perform(get(turns).requestAttr(ROLE, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].asrCloud").value("raw cloud secret"))
                .andExpect(jsonPath("$.items[0].asrLocal").value("raw local secret"));

        // q only searches transcripts for admin requests when transcript capture is enabled.
        mvc.perform(get(turns).param("q", "raw cloud secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(turns).param("q", "raw cloud secret").requestAttr(ROLE, "viewer"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(turns).param("q", "raw cloud secret").requestAttr(ROLE, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        // abnormal addendum: true restricts to primary_failure <> 'none'; false is a no-op.
        mvc.perform(get(turns).param("abnormal", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get(turns).param("abnormal", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        mvc.perform(get(turns).param("abnormal", "not-a-bool"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));

        // Bad cursor, limit and numeric filters.
        for (String bad : new String[]{"cursor=bm9wZQ", "cursor=!!!not-base64!!!", "limit=0", "limit=201",
                "limit=abc", "limit=-1", "minTtfr=abc", "maxTtfa=xyz", "abnormal=nope"}) {
            mvc.perform(get(turns + "&" + bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"))
                    .andExpect(jsonPath("$.message").exists());
        }
        mvc.perform(get(turns + "&limit=1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));

        // Detail: viewer still gets HTTP 200 with redacted transcripts.
        mvc.perform(get(BASE + "/turns/t1").requestAttr(ROLE, "viewer"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fact.asrCloud").value("[redacted]"))
                .andExpect(jsonPath("$.fact.asrLocal").value("[redacted]"))
                .andExpect(jsonPath("$.events").isArray())
                .andExpect(jsonPath("$.events.length()").value(0))
                .andExpect(jsonPath("$.domainOperations").isArray());
        mvc.perform(get(BASE + "/turns/t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fact.asrCloud").value("[redacted]"));
        mvc.perform(get(BASE + "/turns/t1").requestAttr(ROLE, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fact.asrCloud").value("raw cloud secret"))
                .andExpect(jsonPath("$.fact.asrLocal").value("raw local secret"));
        mvc.perform(get(BASE + "/turns/t1").param("includeRaw", "false").requestAttr(ROLE, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fact.turnId").value("t1"))
                .andExpect(jsonPath("$.events.length()").value(0))
                .andExpect(jsonPath("$.domainOperations.length()").value(0));

        // Admin without transcript capture enabled is still redacted.
        TelemetryProperties noTranscripts = props(false);
        LiveTailBroker otherBroker = new LiveTailBroker();
        try {
            TelemetryV2QueryService otherService = new TelemetryV2QueryService(noTranscripts,
                    new ObjectMapper(), Clock.systemUTC());
            MockMvc otherMvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2QueryController(otherService, otherBroker, noTranscripts)).build();
            otherMvc.perform(get(BASE + "/turns/t1").requestAttr(ROLE, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.fact.asrCloud").value("[redacted]"));
            otherMvc.perform(get(BASE + "/turns?from=0&to=100000").param("q", "raw cloud secret")
                            .requestAttr(ROLE, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(0));
        } finally {
            otherBroker.close();
        }

        mvc.perform(get(BASE + "/turns/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").exists());

        // Compare validation and shape.
        mvc.perform(get(BASE + "/compare").param("from", "0").param("to", "100000")
                        .param("leftSpec", "flavor:open").param("rightSpec", "flavor:iflytek"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.left.spec").value("flavor:open"))
                .andExpect(jsonPath("$.left.n").value(1))
                .andExpect(jsonPath("$.right.n").value(0))
                .andExpect(jsonPath("$.rows.length()").value(7))
                .andExpect(jsonPath("$.rows[0].key").value("abnormalRate"))
                .andExpect(jsonPath("$.comparability.comparable").value(false));
        for (String bad : new String[]{"leftSpec=bogus&rightSpec=flavor:open", "leftSpec=flavor:open",
                "leftSpec=&rightSpec=flavor:open", "leftSpec=flavor:open&rightSpec=flavor:nope"}) {
            mvc.perform(get(BASE + "/compare?from=0&to=100000&" + bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"))
                    .andExpect(jsonPath("$.message").exists());
        }

        // Missing schema on the request path is still HTTP 200 with empty-shaped data.
        TelemetryProperties absentDb = new TelemetryProperties(true, tmp.resolve("absent.db").toString(),
                tmp.resolve("audio-absent").toString(), 7, "", "", false, 1L << 30, "", true, true);
        LiveTailBroker absentBroker = new LiveTailBroker();
        try {
            TelemetryV2QueryService absentService = new TelemetryV2QueryService(absentDb);
            MockMvc absentMvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2QueryController(absentService, absentBroker, absentDb)).build();
            absentMvc.perform(get(BASE + "/overview?from=0&to=1000"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalTurns").value(0))
                    .andExpect(jsonPath("$.latency.ttfr.count").value(0));
            absentMvc.perform(get(BASE + "/turns/whatever"))
                    .andExpect(status().isNotFound());
        } finally {
            absentBroker.close();
        }
    }

    @Test
    void busyReadPoolMapsTo503WithRetryAfterAndJsonBody() throws Exception {
        TelemetryV2QueryService mockService = mock(TelemetryV2QueryService.class);
        when(mockService.overview(any(TelemetryV2QueryService.Filter.class), anyBoolean()))
                .thenThrow(new TelemetryV2QueryService.Busy("read pool exhausted"));
        LiveTailBroker localBroker = new LiveTailBroker();
        try {
            MockMvc busyMvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2QueryController(mockService, localBroker, props)).build();
            busyMvc.perform(get(overviewUrl()))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "5"))
                    .andExpect(jsonPath("$.error").value("service_unavailable"))
                    .andExpect(jsonPath("$.message").value("read pool exhausted"));
        } finally {
            localBroker.close();
        }
    }

    @Test
    void liveEndpointStartsSseStreamRegistersSubscriberAndSendsSnapshot() throws Exception {
        MvcResult result = mvc.perform(get(BASE + "/live").param("device", "d1")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .requestAttr(ROLE, "viewer"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        assertEquals(1, broker.subscriberCount());
        org.awaitility.Awaitility.await().until(() ->
                result.getResponse().getContentAsString().contains("\"turnId\":\"t1\""));
        // MockMvc commits SSE headers with the first asynchronous write.
        header().string("Content-Type", containsString("text/event-stream")).match(result);
        String content = result.getResponse().getContentAsString();
        assertTrue(content.contains("event:turn"), "SSE response should start with a turn snapshot: " + content);
        assertTrue(content.contains("\"turnId\":\"t1\""), content);
        assertTrue(content.contains("\"asrCloud\":\"[redacted]\""), content);
        assertTrue(!content.contains("raw cloud secret"), content);
        // A device that matches nothing still gets a stream (subscriber registered, no snapshot turn).
        MvcResult empty = mvc.perform(get(BASE + "/live").param("device", "nobody")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        assertEquals(2, broker.subscriberCount());
        assertTrue(empty.getResponse().getContentAsString().isEmpty()
                || !empty.getResponse().getContentAsString().contains("event:turn"));

        // Admin with transcript capture enabled sees raw transcripts in the snapshot.
        broker.close();
        broker = new LiveTailBroker();
        TelemetryV2QueryService adminService = new TelemetryV2QueryService(props,
                new ObjectMapper(), Clock.systemUTC());
        MockMvc adminMvc = MockMvcBuilders.standaloneSetup(
                new TelemetryV2QueryController(adminService, broker, props)).build();
        MvcResult adminResult = adminMvc.perform(get(BASE + "/live")
                        .accept(MediaType.TEXT_EVENT_STREAM).requestAttr(ROLE, "admin"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        org.awaitility.Awaitility.await().until(() ->
                adminResult.getResponse().getContentAsString().contains("raw cloud secret"));
        String adminContent = adminResult.getResponse().getContentAsString();
        assertTrue(adminContent.contains("raw cloud secret"), adminContent);
    }
}
