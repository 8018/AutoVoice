package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.TURN;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.count;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.envelope;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.ev;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.gzip;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.map;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Standalone MockMvc tests for the raw-body ingest controller (plain JSON and gzip). */
class TelemetryV2IngestControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String URL = "/api/v2/telemetry/ingest";

    private static TelemetryEventV2 event(String uid, String turn, String stage, long epoch, long mono) {
        return ev(uid, turn, stage, epoch, mono).payload(map("entryType", "wake")).build();
    }

    private static TelemetryEnvelopeV2 smallEnvelope(String turn, long epoch) {
        return envelope(
                event(turn + ":1", turn, "utterance_start", epoch, epoch),
                ev(turn + ":2", turn, "vad_end", epoch + 10, epoch + 10).build());
    }

    @Test
    void plainJsonAndGzipRequestsAreAcceptedAndEnqueued(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("controller.db");
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 1_000_000L)) {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2IngestController(pipeline, MAPPER)).build();

            byte[] plain = MAPPER.writeValueAsBytes(smallEnvelope("plain-turn", 1000L));
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(plain))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.accepted").value(true))
                    .andExpect(jsonPath("$.count").value(2));

            TelemetryEnvelopeV2 second = smallEnvelope("gzip-turn", 2000L);
            byte[] compressed = gzip(MAPPER.writeValueAsBytes(second));
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .header("Content-Encoding", "gzip").content(compressed))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.accepted").value(true))
                    .andExpect(jsonPath("$.count").value(2));

            assertEquals(true, pipeline.awaitIdle(10_000));
            assertEquals(2L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            assertEquals(4L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
        }
    }

    @Test
    void invalidJsonSchemaEventsAndEncodingReturn400(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("controller-bad.db");
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 1_000_000L)) {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2IngestController(pipeline, MAPPER)).build();

            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("{not json"))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(""))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"events\":[]}"))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content("[]"))
                    .andExpect(status().isBadRequest());

            TelemetryEnvelopeV2 wrongSchema = new TelemetryEnvelopeV2(1, "dev", "m", "open",
                    "1.0", "cfg", null, java.util.List.of());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(wrongSchema)))
                    .andExpect(status().isBadRequest());

            TelemetryEnvelopeV2 missingUid = envelope(
                    ev("", TURN, "vad", 1000L, 1000L).build());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(missingUid)))
                    .andExpect(status().isBadRequest());

            TelemetryEnvelopeV2 missingStage = envelope(
                    ev("bad-stage", TURN, "", 1000L, 1000L).build());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(missingStage)))
                    .andExpect(status().isBadRequest());

            TelemetryEnvelopeV2 missingEpoch = envelope(
                    ev("bad-epoch", TURN, "vad", null, 1000L).build());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(missingEpoch)))
                    .andExpect(status().isBadRequest());

            TelemetryEventV2[] tooMany = new TelemetryEventV2[513];
            for (int i = 0; i < tooMany.length; i++) {
                tooMany[i] = ev("bulk-" + i, TURN, "vad", 1L + i, 1L + i).build();
            }
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(envelope(tooMany))))
                    .andExpect(status().isBadRequest());

            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .header("Content-Encoding", "br").content(new byte[]{1, 2, 3}))
                    .andExpect(status().isBadRequest());
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .header("Content-Encoding", "gzip").content(new byte[]{1, 2, 3}))
                    .andExpect(status().isBadRequest());

            assertEquals(0L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(0L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
            // The controller must remain usable after invalid requests.
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(smallEnvelope(TURN, 1000L))))
                    .andExpect(status().isAccepted());
            assertEquals(true, pipeline.awaitIdle(10_000));
            assertEquals(1L, count(db, "SELECT COUNT(*) FROM v2_turn_facts"));
        }
    }

    @Test
    void oversizedRawOrDecompressedBodyReturns413(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("controller-large.db");
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 1_000_000L)) {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2IngestController(pipeline, MAPPER)).build();

            byte[] tooLarge = new byte[TelemetryV2IngestController.MAX_BODY_BYTES + 1];
            java.util.Arrays.fill(tooLarge, (byte) ' ');
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(tooLarge))
                    .andExpect(status().isPayloadTooLarge());

            // A gzip payload whose compressed form is small but whose JSON exceeds the cap.
            byte[] bigJson = new byte[TelemetryV2IngestController.MAX_BODY_BYTES + 100];
            java.util.Arrays.fill(bigJson, (byte) ' ');
            byte[] compressedBomb = gzip(bigJson);
            assertEquals(true, compressedBomb.length < TelemetryV2IngestController.MAX_BODY_BYTES);
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                            .header("Content-Encoding", "gzip").content(compressedBomb))
                    .andExpect(status().isPayloadTooLarge());
            assertEquals(0L, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
        }
    }

    @Test
    void queueUnavailableAfterCloseReturns503(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("controller-closed.db");
        BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 1_000_000L);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new TelemetryV2IngestController(pipeline, MAPPER)).build();
        pipeline.close();
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(smallEnvelope(TURN, 1000L))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.accepted").value(false));
    }

    @Test
    void emptyEnvelopeIsAcceptedWithZeroCount(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("controller-empty.db");
        try (BatchIngestPipeline pipeline = new BatchIngestPipeline(props(db, false),
                () -> 1_000_000L)) {
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new TelemetryV2IngestController(pipeline, MAPPER)).build();
            byte[] body = MAPPER.writeValueAsBytes(new TelemetryEnvelopeV2(2, "dev", "m", "open",
                    "1.0", "cfg", null, java.util.List.of()));
            mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.count").value(0));
            assertEquals(true, pipeline.awaitIdle(5_000));
        }
    }
}
