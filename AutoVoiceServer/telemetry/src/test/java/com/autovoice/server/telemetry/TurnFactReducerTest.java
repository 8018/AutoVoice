package com.autovoice.server.telemetry;

import com.autovoice.server.telemetry.TelemetryV2Models.RawEventRow;
import com.autovoice.server.telemetry.TelemetryV2Models.TurnFact;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.TURN;
import static com.autovoice.server.telemetry.TelemetryV2TestSupport.raw;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnFactReducerTest {

    private static final long CREATED = 1_000_000L;
    private static final long UPDATED = 2_000_000L;

    private static TurnFact reduce(List<RawEventRow> rows) {
        return TurnFactReducer.reduce(rows, CREATED, UPDATED);
    }

    /** G2-01-like cloud timeout, local fallback success, cache hit, wake entry. */
    private static List<RawEventRow> cloudTimeoutLocalFallback() {
        return List.of(
                raw(1, "e01", TURN, "utterance_start", 1000, 1000L)
                        .payload("{\"entryType\":\"wake\",\"text\":\"open the window\"}").build(),
                raw(2, "e02", TURN, "vad", 1010, 1500L).phase("start").build(),
                raw(3, "e03", TURN, "vad", 1500, 2000L).phase("end")
                        .payload("{\"segmentCount\":1}").build(),
                raw(4, "e04", TURN, "local_nlu", 1600, 2110L).build(),
                raw(5, "e05", TURN, "cloud_arbiter", 1700, null)
                        .payload("{\"route\":\"llm\"}").build(),
                raw(6, "e06", TURN, "device_arbiter", 2400, 2410L)
                        .payload("{\"route\":\"local\",\"reason\":\"cloud_timeout_use_local\"}").build(),
                raw(7, "e07", TURN, "execute", 2415, 2420L).result("applied")
                        .operationId("window.power_on")
                        .payload("{\"intent\":\"vehicle/window.power_on\"}").build(),
                raw(8, "e08", TURN, "tts_cache_hit", 2421, 2421L).build(),
                raw(9, "e09", TURN, "tts_play_request", 2440, 2440L).build(),
                raw(10, "e10", TURN, "tts_play_start", 2500, 2590L).build(),
                raw(11, "e11", TURN, "tts_play_end", 3000, 3000L).result("completed")
                        .payload("{\"event\":\"completed\"}").build(),
                raw(12, "e12", TURN, "turn_finished", 3100, 3100L)
                        .payload("{\"entryType\":\"wake\"}").build());
    }

    @Test
    void g2LikeCloudTimeoutFallbackReducesAllLatencyAndStateFields() {
        TurnFact f = reduce(cloudTimeoutLocalFallback());

        assertEquals("wake", f.entryType());
        assertEquals("vehicle", f.domain());
        assertEquals("window.power_on", f.operationId());
        assertEquals(1000L, f.startEpochMs());
        assertEquals(3100L, f.endEpochMs());
        assertEquals(0L, f.bucket5m());
        assertEquals("fallback", f.arbiterState());
        assertEquals("applied", f.executionState());
        assertEquals("completed", f.playbackState());
        assertEquals("none", f.primaryFailure());
        assertEquals("local_fallback_timeout", f.finalRoute());
        assertEquals("llm", f.cloudRoute());
        assertEquals("hit", f.ttsCacheState());
        assertEquals("none", f.bargeInType());
        assertEquals(420L, f.ttfrMs());
        assertEquals(590L, f.ttfaMs());
        assertEquals(110L, f.localNluMs());
        assertNull(f.cloudAsrMs());
        assertNull(f.llmTotalMs());
        assertNull(f.llmTtftMs());
        assertEquals(410L, f.arbiterWaitMs());
        assertNull(f.ttsSynthMs());
        assertEquals(150L, f.ttsStartupMs());
        assertEquals("valid", f.latencyState());
        // This fixture uses event_epoch_ms as received_ms, so the 2.1 s epoch spread
        // satisfies the contract's max(received_ms) - min(received_ms) > 500 late rule.
        assertTrue(f.hasLateEvent());
        assertFalse(f.hasBadPayload());
        assertFalse(f.hasConflict());
        assertEquals(0L, f.clockSkewMs());
        assertEquals(0L, f.revision());
        assertEquals(CREATED, f.createdMs());
        assertEquals(UPDATED, f.updatedMs());
        assertFalse(f.abnormal());
    }

    @Test
    void reductionIsIndependentOfArrivalOrderAndDuplicateRows() {
        List<RawEventRow> rows = cloudTimeoutLocalFallback();
        TurnFact expected = reduce(rows);

        List<RawEventRow> reversed = new ArrayList<>(rows);
        Collections.reverse(reversed);
        assertEquals(expected, reduce(reversed));

        List<RawEventRow> withDuplicates = new ArrayList<>(rows);
        withDuplicates.addAll(rows);
        withDuplicates.addAll(rows);
        Random random = new Random(42);
        for (int i = 0; i < 15; i++) {
            Collections.shuffle(withDuplicates, random);
            assertEquals(expected, reduce(new ArrayList<>(withDuplicates)), "permutation " + i);
        }
    }

    @Test
    void metadataUsesLatestNonBlankValueAndIntentDomainAcceptsOptionalSlash() {
        List<RawEventRow> rows = List.of(
                raw(1, "m1", TURN, "utterance_start", 100, 100L)
                        .session("s1").device("d1").model("ModelA").flavor("iflytek")
                        .appVersion("1.0").configVersion("c1").operationId("op-old")
                        .payload("{\"source\":\"button\"}").build(),
                raw(2, "m2", TURN, "vad_end", 200, 500L)
                        .session("s2").device("d2").model("ModelB").flavor("open")
                        .appVersion("1.1").configVersion("c2").operationId("op-new")
                        .received(220).build(),
                raw(3, "m3", TURN, "execute", 300, 520L)
                        .session("").device("").model("").appVersion("")
                        .configVersion("").operationId("").result("applied")
                        .payload("{\"intent\":\"vehicle/window.power_on\"}").build());

        TurnFact f = reduce(rows);
        assertEquals("s2", f.sessionId());
        assertEquals("d2", f.deviceId());
        assertEquals("ModelB", f.deviceModel());
        assertEquals("open", f.appFlavor());
        assertEquals("1.1", f.appVersion());
        assertEquals("c2", f.configVersion());
        assertEquals("op-new", f.operationId());
        assertEquals("button", f.entryType());
        assertEquals("vehicle", f.domain());
        assertEquals(20L, f.ttfrMs());
        assertNull(f.endEpochMs());
    }

    @Test
    void explicitDomainWinsOverExecuteIntentAndPayloadDomainIsFallback() {
        TurnFact explicit = reduce(List.of(
                raw(1, "d1", TURN, "utterance_start", 100, 100L).domain("vehicle")
                        .payload("{\"entryType\":\"text\"}").build(),
                raw(2, "d2", TURN, "execute", 200, 300L).result("applied")
                        .payload("{\"intent\":\"navigation/plan\",\"domain\":\"skill\"}").build()));
        assertEquals("vehicle", explicit.domain());

        TurnFact fallback = reduce(List.of(
                raw(1, "p1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"text\"}").build(),
                raw(2, "p2", TURN, "execute", 200, 300L).result("applied")
                        .payload("{\"domain\":\"skill\"}").build()));
        assertEquals("skill", fallback.domain());

        TurnFact trailingUnknownDoesNotOverwrite = reduce(List.of(
                raw(1, "u1", TURN, "navigation_operation", 100, 100L).domain("navigation")
                        .operationId("uri_submit").build(),
                raw(2, "u2", TURN, "tts_play_end", 200, 200L).domain("unknown").build(),
                raw(3, "u3", TURN, "turn_finished", 300, 300L).domain("unknown").build()));
        assertEquals("navigation", trailingUnknownDoesNotOverwrite.domain());

        TurnFact vehicleAlias = reduce(List.of(
                raw(1, "c1", TURN, "execute", 100, 100L).domain("climate")
                        .payload("{\"intent\":\"climate/power_on\"}").build(),
                raw(2, "c2", TURN, "tts_play_end", 200, 200L).domain("unknown").build()));
        assertEquals("vehicle", vehicleAlias.domain());
    }

    @Test
    void voiceAnchorIsLastVadEndWhileTextAnchorIsEarliestUtteranceStart() {
        TurnFact voice = reduce(List.of(
                raw(1, "v1", TURN, "utterance_start", 100, 10L)
                        .payload("{\"source\":\"wake\"}").build(),
                raw(2, "v2", TURN, "vad", 110, 20L).phase("end").build(),
                raw(3, "v3", TURN, "vad", 120, 30L).phase("end").build(),
                raw(4, "v4", TURN, "vad_end", 140, 60L).build(),
                raw(5, "v5", TURN, "local_nlu", 150, 70L).build(),
                raw(6, "v6", TURN, "tts_play_start", 160, 80L).build()));
        assertEquals("wake", voice.entryType());
        assertEquals(20L, voice.ttfaMs());
        assertEquals(10L, voice.localNluMs());
        assertEquals(20L, voice.ttfrMs());

        TurnFact text = reduce(List.of(
                raw(1, "t1", TURN, "utterance_start", 100, 5000L)
                        .payload("{\"entry_type\":\"text\"}").build(),
                raw(2, "t2", TURN, "vad_end", 101, 9000L).build(),
                raw(3, "t3", TURN, "utterance_start", 102, 6000L).build(),
                raw(4, "t4", TURN, "first_feedback", 110, 5500L).build(),
                raw(5, "t5", TURN, "tts_play_request", 119, 5400L).build(),
                raw(6, "t6", TURN, "tts_play_start", 120, 5600L).build()));
        assertEquals("text", text.entryType());
        assertEquals(500L, text.ttfrMs());
        assertEquals(600L, text.ttfaMs());
        assertEquals(200L, text.ttsStartupMs());
        assertEquals("valid", text.latencyState());
    }

    @Test
    void negativeLatencyInvalidatesOnlyThatMetricAndMarksFactInvalid() {
        TurnFact f = reduce(List.of(
                raw(1, "f1", TURN, "utterance_start", 100, 1000L)
                        .payload("{\"entry_type\":\"followup\"}").build(),
                raw(2, "f2", TURN, "vad", 110, 2000L).phase("end").build(),
                raw(3, "f3", TURN, "local_nlu", 120, 2100L).build(),
                raw(4, "f4", TURN, "first_feedback", 125, 1950L).build(),
                raw(5, "f5", TURN, "execute", 130, 2420L).result("applied").build(),
                raw(6, "f6", TURN, "tts_play_request", 135, 2400L).build(),
                raw(7, "f7", TURN, "tts_play_start", 140, 2600L).build()));

        assertEquals("invalid", f.latencyState());
        assertNull(f.ttfrMs());
        assertEquals(600L, f.ttfaMs());
        assertEquals(100L, f.localNluMs());
        assertEquals(200L, f.ttsStartupMs());
        assertEquals("none", f.primaryFailure());
    }

    @Test
    void latencyAboveTwoMinutesIsAlsoInvalid() {
        TurnFact f = reduce(List.of(
                raw(1, "u1", TURN, "utterance_start", 100, 1000L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "u2", TURN, "vad_end", 110, 2000L).build(),
                raw(3, "u3", TURN, "tts_play_start", 120, 122_001L).build()));

        assertEquals("invalid", f.latencyState());
        assertNull(f.ttfrMs());
        assertNull(f.ttfaMs());
    }

    @Test
    void lateBadPayloadAndPlaybackConflictsAreDetected() {
        TurnFact f = reduce(List.of(
                raw(1, "c1", TURN, "utterance_start", 1000, 1000L)
                        .payload("{\"entryType\":\"wake\"}").received(980).build(),
                raw(2, "c2", TURN, "vad_end", 1100, 1100L).build(),
                raw(3, "c3", TURN, "tts_play_start", 1200, 1200L).build(),
                raw(4, "c4", TURN, "tts_play_end", 1300, 1300L).result("completed")
                        .payload("{\"event\":\"failed\"}").build(),
                raw(5, "c5", TURN, "tts_play_end", 1400, 1400L).result("failed")
                        .payload("{\"event\":\"failed\"}").build(),
                raw(6, "c6", TURN, "cloud_asr", 1500, null).payload("not-json").build(),
                raw(7, "c7", TURN, "turn_finished", 1600, 1600L)
                        .payload("{\"badPayload\":true}").received(2600).build()));

        assertEquals("failed", f.playbackState());
        assertEquals("playback", f.primaryFailure());
        assertTrue(f.abnormal());
        assertTrue(f.hasLateEvent());
        assertTrue(f.hasBadPayload());
        assertTrue(f.hasConflict());
        assertEquals(-20L, f.clockSkewMs());
        assertEquals(1600L, f.endEpochMs());
        assertEquals(100L, f.ttfrMs());
        assertEquals(100L, f.ttfaMs());
        assertEquals("valid", f.latencyState());
    }

    @Test
    void timeoutIsPrimaryFailureOnlyFromTerminalReasons() {
        TurnFact timeout = reduce(List.of(
                raw(1, "o1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "o2", TURN, "vad_end", 110, 200L).build(),
                raw(3, "o3", TURN, "turn_finished", 200, 300L).result("timeout")
                        .payload("{\"entryType\":\"wake\"}").build()));
        assertEquals("timeout", timeout.primaryFailure());
        assertTrue(timeout.abnormal());
        assertEquals("missing", timeout.latencyState());

        // A cloud_timeout_use_local fallback does not make the turn a timeout failure.
        TurnFact fallback = reduce(List.of(
                raw(1, "o4", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "o5", TURN, "vad_end", 110, 200L).build(),
                raw(3, "o6", TURN, "device_arbiter", 120, 250L)
                        .payload("{\"route\":\"local\",\"reason\":\"cloud_timeout_use_local\"}").build(),
                raw(4, "o7", TURN, "turn_finished", 130, 300L).result("completed")
                        .payload("{\"entryType\":\"wake\"}").build()));
        assertEquals("none", fallback.primaryFailure());
        assertEquals("local_fallback_timeout", fallback.finalRoute());
    }

    @Test
    void bothFailedIsArbiterFailureAndInterruptedBargeInIsNotAbnormal() {
        TurnFact bothFailed = reduce(List.of(
                raw(1, "x1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "x2", TURN, "device_arbiter", 120, 200L)
                        .payload("{\"reason\":\"both_failed\"}").build()));
        assertEquals("failed", bothFailed.arbiterState());
        assertEquals("both_failed", bothFailed.finalRoute());
        assertEquals("arbiter", bothFailed.primaryFailure());
        assertEquals("absent", bothFailed.executionState());
        assertEquals("absent", bothFailed.playbackState());

        TurnFact userBargeIn = reduce(List.of(
                raw(1, "y1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "y2", TURN, "vad_end", 110, 200L).build(),
                raw(3, "y3", TURN, "tts_play_start", 120, 300L).build(),
                raw(4, "y4", TURN, "tts_play_interrupted", 130, 400L)
                        .payload("{\"bargeInType\":\"user_barge_in\"}").build()));
        assertEquals("interrupted", userBargeIn.playbackState());
        assertEquals("user_barge_in", userBargeIn.bargeInType());
        assertEquals("none", userBargeIn.primaryFailure());

        TurnFact systemPreempted = reduce(List.of(
                raw(1, "z1", TURN, "utterance_start", 100, 100L).build(),
                raw(2, "z2", TURN, "tts_play_start", 120, 300L).build(),
                raw(3, "z3", TURN, "tts_play_interrupted", 130, 400L)
                        .payload("{}").build()));
        assertEquals("system_preempted", systemPreempted.bargeInType());
        assertEquals("none", systemPreempted.primaryFailure());
    }

    @Test
    void statePrecedenceAndCloudRouteMultipleAreDeterministic() {
        TurnFact f = reduce(List.of(
                raw(1, "s1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "s2", TURN, "vad_end", 110, 200L).build(),
                raw(3, "s3", TURN, "execute", 120, 300L).result("applied").build(),
                raw(4, "s4", TURN, "execute", 130, 310L).result("rejected").build(),
                raw(5, "s5", TURN, "tts_play_request", 140, 320L).build(),
                raw(6, "s6", TURN, "tts_play_start", 150, 330L).build(),
                raw(7, "s7", TURN, "tts_play_end", 160, 340L).result("completed")
                        .payload("{\"event\":\"completed\"}").build(),
                raw(8, "s8", TURN, "tts_play_interrupted", 170, 350L)
                        .payload("{\"bargeInType\":\"user_barge_in\"}").build(),
                raw(9, "s9", TURN, "cloud_arbiter", 180, null)
                        .payload("{\"route\":\"llm\"}").build(),
                raw(10, "s10", TURN, "cloud_arbiter", 190, null)
                        .payload("{\"route\":\"skill\"}").build(),
                raw(11, "s11", TURN, "device_arbiter", 200, null)
                        .payload("{\"route\":\"local\",\"reason\":\"priority\"}").build(),
                raw(12, "s12", TURN, "device_arbiter", 210, null)
                        .payload("{\"route\":\"cloud\",\"reason\":\"cloud_won\"}").build()));

        assertEquals("rejected", f.executionState());
        assertEquals("interrupted", f.playbackState());
        assertEquals("user_barge_in", f.bargeInType());
        assertEquals("routed", f.arbiterState());
        assertEquals("multiple", f.cloudRoute());
        assertEquals("local_priority", f.finalRoute());
        assertTrue(f.hasConflict());
    }

    @Test
    void transcriptsAreStoredOnlyWhenNotRedacted() {
        TurnFact ok = reduce(List.of(
                raw(1, "a1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "a2", TURN, "vad_end", 110, 200L).build(),
                raw(3, "a3", TURN, "cloud_asr", 120, null)
                        .payload("{\"text\":\"打开车窗\"}").build(),
                raw(4, "a4", TURN, "local_asr", 121, null)
                        .payload("{\"text\":\"打开车窗本地\"}").build()));
        assertEquals("打开车窗", ok.asrCloud());
        assertEquals("打开车窗本地", ok.asrLocal());

        TurnFact redacted = reduce(List.of(
                raw(1, "a5", TURN, "utterance_start", 100, 100L)
                        .payload("{\"entryType\":\"wake\"}").build(),
                raw(2, "a6", TURN, "cloud_asr", 120, null)
                        .payload("{\"text\":\"open the window\"}").build(),
                raw(3, "a7", TURN, "cloud_asr", 130, null)
                        .payload("{\"text\":\"[redacted]\"}").build(),
                raw(4, "a8", TURN, "cloud_asr", 140, null)
                        .payload("{\"text\":\"[blocked]\"}").build()));
        assertNull(redacted.asrCloud());
        assertNull(redacted.asrLocal());
    }

    @Test
    void v1PayloadShapedEventsStillReduce() {
        TurnFact f = reduce(List.of(
                raw(1, "w1", TURN, "utterance_start", 100, 100L)
                        .payload("{\"source\":\"wake\"}").build(),
                raw(2, "w2", TURN, "vad_end", 110, 1000L).build(),
                raw(3, "w3", TURN, "cloud_arbiter", 120, null)
                        .payload("{\"route\":\"llm\"}").build(),
                raw(4, "w4", TURN, "device_arbiter", 130, null)
                        .payload("{\"route\":\"cloud\",\"reason\":\"cloud_won\"}").build(),
                raw(5, "w5", TURN, "tts_play_start", 140, 1100L).build(),
                raw(6, "w6", TURN, "tts_play_end", 150, 1200L)
                        .payload("{\"event\":\"completed\",\"result\":\"completed\"}").build(),
                raw(7, "w7", TURN, "tts_cache_hit", 160, 1200L).build(),
                raw(8, "w8", TURN, "turn_finished", 170, 1300L)
                        .payload("{\"source\":\"wake\"}").build()));
        assertEquals("wake", f.entryType());
        assertEquals("routed", f.arbiterState());
        assertEquals("cloud_won", f.finalRoute());
        assertEquals("llm", f.cloudRoute());
        assertEquals("completed", f.playbackState());
        assertEquals("hit", f.ttsCacheState());
        assertFalse(f.hasConflict());
        assertEquals(100L, f.ttfrMs());
        assertEquals(100L, f.ttfaMs());
    }

    @Test
    void cloudRouteUnknownValueBecomesOther() {
        TurnFact f = reduce(List.of(
                raw(1, "r1", TURN, "utterance_start", 100, 100L).build(),
                raw(2, "r2", TURN, "cloud_arbiter", 120, null)
                        .payload("{\"route\":\"experimental\"}").build()));
        assertEquals("other", f.cloudRoute());
        assertEquals("absent", f.arbiterState());
        assertEquals("absent", f.finalRoute());
    }

    @Test
    void knownAppFlavorIsNotOverwrittenByLaterUnknownServerEvent() {
        TurnFact f = reduce(List.of(
                raw(1, "f1", TURN, "utterance_start", 100, 100L).flavor("iflytek").build(),
                raw(2, "f2", TURN, "cloud_asr", 120, null).emitter("server").flavor("unknown")
                        .payload("{\"text\":\"打开空调\"}").build(),
                raw(3, "f3", TURN, "turn_finished", 150, 150L).flavor("unknown").build()));
        assertEquals("iflytek", f.appFlavor());
    }

    @Test
    void v1DeviceRoundAdapterReusesDeterministicClientEventUidForDedup() {
        var event = new com.autovoice.server.contracts.telemetry.TelemetryEvent(
                "utterance_start", 1000L, "info",
                java.util.Map.of("appFlavor", "iflytek", "seq", 0, "deviceModel", "PHB110"),
                "", "", "", "", "", "", "", "sess-1", TURN, 0L);
        var round = new TelemetryService.DeviceRoundPayload(
                TURN, "sess-1", "demo-1", "button", 1000L, 1200L, List.of(event), TURN);
        var envelope = TelemetryV1Adapter.fromDeviceRound(round, List.of(event));
        assertEquals("iflytek", envelope.appFlavor());
        assertEquals(1, envelope.events().size());
        assertEquals(TURN + ":client:0", envelope.events().get(0).eventUid());

        // Late client events forwarded via POST /api/telemetry/events carry client seq too.
        var lateClientEvent = new com.autovoice.server.contracts.telemetry.TelemetryEvent(
                "execute", 1250L, "info",
                java.util.Map.of("result", "applied", "seq", 9),
                "", "", "", "", "", "", "", "sess-1", TURN, 9L);
        var lateEnvelope = TelemetryV1Adapter.fromServerEvent(TURN, lateClientEvent, "sess-1", "demo-1");
        assertEquals(1, lateEnvelope.events().size());
        assertEquals(TURN + ":client:9", lateEnvelope.events().get(0).eventUid());
    }
}
