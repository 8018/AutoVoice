package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.invite.DeviceIdentity;
import com.autovoice.server.contracts.invite.InviteRecorder;
import com.autovoice.server.contracts.invite.UploadAccess;
import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InviteTelemetryTest {
    private static final DeviceIdentity ID = new DeviceIdentity("member", "device", 1, "jkt");
    private final TelemetryService service = mock(TelemetryService.class);

    private MockMvc mvc(boolean enabled) {
        return mvc(enabled, service);
    }

    private MockMvc mvc(boolean enabled, TelemetryService target) {
        var beans = new DefaultListableBeanFactory();
        if (enabled) beans.registerSingleton("access", (UploadAccess) (method, path, auth, proof) ->
                "DPoP test".equals(auth) && "fresh".equals(proof) ? ID : null);
        return MockMvcBuilders.standaloneSetup(new TelemetryController(target))
                .addInterceptors(new TelemetryAuthInterceptor("legacy", "admin", "viewer", true,
                        beans.getBeanProvider(UploadAccess.class))).build();
    }

    @Test void noFallbackAndNoReadOrManagementWithUploadProof() throws Exception {
        var api = mvc(true);
        api.perform(post("/api/telemetry/round").header("X-Telemetry-Token", "legacy"))
                .andExpect(status().isUnauthorized());
        api.perform(get("/api/telemetry/rounds").header("X-Telemetry-Token", "legacy"))
                .andExpect(status().isUnauthorized());
        api.perform(post("/api/telemetry/audio/diagnostic").header("Authorization", "DPoP test")
                .header("DPoP", "fresh")).andExpect(status().isUnauthorized());
        mvc(false).perform(post("/api/telemetry/round")).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(service);
    }

    @Test void boundUploadRejectsImpersonation() throws Exception {
        var api = mvc(true);
        api.perform(post("/api/telemetry/round").header("Authorization", "DPoP test").header("DPoP", "fresh")
                .contentType("application/json").content("""
                        {"utteranceId":"same","deviceId":"other"}
                        """)).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
        api.perform(post("/api/telemetry/events").header("Authorization", "DPoP test").header("DPoP", "fresh")
                .contentType("application/json").content("""
                        {"utteranceId":"same","events":[{"stage":"vad","seq":1}]}
                        """)).andExpect(status().isOk());
        verify(service).recordDeviceRound(argThat(r -> r.deviceId().equals("device")
                && r.utteranceId().equals(new UploadOwner(ID).turn("same"))
                && r.events().getFirst().subject().equals("member")));
    }

    @Test void missingIdentityDropsAndRepeatedBindingMapsOnlyOnce() {
        var records = new java.util.HashMap<String, com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var required = InviteRecorder.requireIdentity(records::put);
        required.record("raw", "llm", "info", java.util.Map.of());
        InviteRecorder.bind(required, null).record("raw", "llm", "info", java.util.Map.of());
        var bound = InviteRecorder.bind(required, ID);
        bound.record("", "llm", "info", java.util.Map.of());
        assertTrue(records.isEmpty());
        InviteRecorder.bind(bound, ID).record("same", "llm", "info", java.util.Map.of("reply", "private"));
        assertEquals(java.util.Set.of(new UploadOwner(ID).turn("same")), records.keySet());
        assertFalse(records.toString().contains("private"));
    }

    @Test void transcriptCaptureOptInRetainsTextAndRecognitionWhilePreservingIdentityAndErrorStrip(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var props = new TelemetryProperties(true, dir.resolve("capture.db").toString(),
                dir.resolve("audio").toString(), 7, "", "admin", false, 100000, "viewer", true, true);
        try (var target = new TelemetryService(props, System::currentTimeMillis)) {
            var bound = InviteRecorder.bind(InviteRecorder.requireIdentity(target), ID);
            assertTrue(bound.capturesTranscripts());
            var cloudEvent = new com.autovoice.server.contracts.telemetry.TelemetryEvent(
                    "cloud_asr", 1000L, "info", java.util.Map.of("backend", "classic", "text", "[redacted]", "error", "secret"));
            bound.recordRecognition("turn-1", cloudEvent, "今天保定天气怎么样");
            bound.record("turn-1", "llm", "info", java.util.Map.of("kind", "text", "llmText", "今天保定晴，最高6度。", "error", "hidden"));
            bound.record("turn-2", "local_nlu", "info", java.util.Map.of("text", "退下", "intent", "conversation/exit_dialogue"));
            assertTrue(target.v2Pipeline().awaitIdle(10_000));

            String key1 = new UploadOwner(ID).turn("turn-1");
            String key2 = new UploadOwner(ID).turn("turn-2");
            var fact1 = target.v2Pipeline().store().findTurnFact(key1);
            var fact2 = target.v2Pipeline().store().findTurnFact(key2);
            assertNotNull(fact1);
            assertEquals("今天保定天气怎么样", fact1.asrCloud());
            assertEquals("今天保定晴，最高6度。", fact1.replyText());
            assertNotNull(fact2);
            assertEquals("退下", fact2.asrLocal());

            var broker = new LiveTailBroker();
            var queryService = new TelemetryV2QueryService(props, broker, new ObjectMapper());
            try {
                var adminDetail = queryService.detail(key1, true, true);
                @SuppressWarnings("unchecked")
                var adminFact = (java.util.Map<String, Object>) adminDetail.get("fact");
                assertEquals("今天保定天气怎么样", adminFact.get("asrCloud"));
                assertEquals("今天保定晴，最高6度。", adminFact.get("replyText"));
                assertFalse(adminDetail.toString().contains("hidden"));

                var viewerDetail = queryService.detail(key1, true, false);
                @SuppressWarnings("unchecked")
                var viewerFact = (java.util.Map<String, Object>) viewerDetail.get("fact");
                assertEquals("[redacted]", viewerFact.get("asrCloud"));
                assertEquals("[redacted]", viewerFact.get("replyText"));
            } finally {
                queryService.closeSummaryRefresher();
                broker.close();
            }
        }
    }

    @Test void v2NamespacesEvenIdenticalEventAndTurnIds() throws Exception {
        var raw = new ObjectMapper().readValue("""
                {"events":[{"eventUid":"same:client:1","turnId":"same"}]}
                """, TelemetryEnvelopeV2.class);
        var a = new UploadOwner(ID);
        var b = new UploadOwner(new DeviceIdentity("member", "other", 2, "key"));
        var first = a.envelope(raw).events().getFirst();
        var second = b.envelope(raw).events().getFirst();
        assertEquals(a.turn("same"), first.turnId());
        assertEquals(a.turn("same:client:1"), first.eventUid());
        assertNotEquals(first.turnId(), second.turnId());
        assertNotEquals(first.eventUid(), second.eventUid());
        assertThrows(IllegalArgumentException.class, () -> b.envelope(a.envelope(raw)));
    }

    @Test void audioAndV2ShareTheAuthenticatedRound(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var props = new TelemetryProperties(true, dir.resolve("test.db").toString(), dir.resolve("audio").toString(),
                7, "", "admin", false, 100000, "viewer", true);
        try (var target = new TelemetryService(props, System::currentTimeMillis)) {
            var api = mvc(true, target);
            target.openDiagnosticAudio("device", 60000);
            api.perform(multipart("/api/telemetry/audio").file("file", new byte[]{1, 2})
                    .param("utteranceId", "same").header("Authorization", "DPoP test").header("DPoP", "fresh"))
                    .andExpect(status().isOk());
            api.perform(post("/api/telemetry/round").header("Authorization", "DPoP test").header("DPoP", "fresh")
                    .contentType("application/json").content("""
                            {"utteranceId":"same","deviceId":"device","events":[]}
                            """)).andExpect(status().isOk());
            var owner = new UploadOwner(ID);
            var raw = new ObjectMapper().readValue("""
                    {"events":[{"eventUid":"same:client:1","turnId":"same","eventEpochMs":1000,
                    "stage":"utterance_start","sessionId":"s"}]}
                    """, TelemetryEnvelopeV2.class);
            assertTrue(target.v2Pipeline().submit(owner.envelope(raw)));
            assertTrue(target.v2Pipeline().awaitIdle(10000));
            String key = owner.turn("same");
            var path = target.v2Pipeline().store().findTurnFact(key).audioPath();
            assertEquals(key + ".wav", path);
            assertEquals(path, target.queryRound(key).audioPath());
            api.perform(get("/api/telemetry/audio/" + path).header("X-Telemetry-Token", "viewer"))
                    .andExpect(status().isUnauthorized());
            api.perform(get("/api/telemetry/audio/" + path).header("X-Telemetry-Token", "admin"))
                    .andExpect(status().isOk());
        }
    }
}
