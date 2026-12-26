package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.springframework.web.server.ResponseStatusException;

class ReleaseTransitionsTest {
    record Observation(String label, int active, boolean unverified, boolean anomaly, String expected) {}
    private static final List<Observation> SIGNALS = List.of(
            new Observation("none reachable", 0, true, false, "unverified"),
            new Observation("stale", 0, false, false, "pending"),
            new Observation("foreign identity", 0, false, true, "partial"),
            new Observation("subset", 1, false, false, "partial"),
            new Observation("subset with mismatch", 1, false, true, "partial"),
            new Observation("all plus unexpected member", 2, false, true, "partial"),
            new Observation("all acknowledged", 2, false, false, "active"));

    @TestFactory Stream<DynamicTest> everyStateByReceiptClass() {
        var states = List.of("confirmed", "deploying", "pending", "partial", "unverified", "recovering", "active");
        assertEquals(new HashSet<>(states.subList(0, 6)), ReleaseTransitions.OPEN);
        return states.stream().flatMap(state -> SIGNALS.stream().map(input ->
                DynamicTest.dynamicTest(state + " / " + input.label(), () -> {
                    String expected = switch (state) {
                        case "active" -> "active";
                        case "recovering" -> input.label().equals("all acknowledged") ? "active" : "recovering";
                        default -> input.expected();
                    };
                    assertEquals(expected, ReleaseTransitions.next(state, 2, input.active(), input.unverified(), input.anomaly()));
                })));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "confirmed,false,true", "deploying,false,true", "pending,false,true", "partial,true,true",
            "unverified,true,true", "recovering,false,false", "active,false,false", "unknown,false,false"})
    void recoveryEligibility(String state, boolean withoutEvidence, boolean withEvidence) {
        assertEquals(withoutEvidence, ReleaseTransitions.canRecover(state, false));
        assertEquals(withEvidence, ReleaseTransitions.canRecover(state, true));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "missing,unverified,missing_instance", "unreachable,unverified,unreachable",
            "unverified,unverified,unreachable", "future,mismatch,future_release_version",
            "stale,pending,stale_release_seq", "id,mismatch,release_id_mismatch", "hash,mismatch,hash_mismatch",
            "build,unverified,build_mismatch", "pending,pending,not_active", "unknown,pending,not_active",
            "active,active,''", "observed,active,''"})
    void onlyVerifiedObservationsAcknowledge(String signal, String state, String reason) {
        var desired = com.autovoice.server.contracts.skill.RuntimeManifest.create("east", "a".repeat(40), 1, 1,
                "ok", "", List.of(), List.of(), List.of(), "amap", Map.of(), "model").withRelease(2, "release");
        var receipt = signal.equals("missing") ? null : new RuntimeManifestClient.Receipt("east",
                Set.of("future", "stale", "id", "hash", "build").contains(signal) ? "active" : signal,
                signal.equals("build") ? "other" : desired.buildSha(), 1,
                signal.equals("hash") ? "other" : desired.contentHash(), "",
                signal.equals("future") ? 3 : signal.equals("stale") ? 1 : 2,
                signal.equals("id") ? "other" : desired.releaseId());
        var result = ReleaseTransitions.observe("east", desired, receipt, 42);
        assertEquals(state, result.state());
        assertEquals(reason, result.reason());
        assertEquals(state.equals("active") ? 2 : 0, result.ackSeq());
        assertEquals(state.equals("active") ? desired.contentHash() : "", result.ackHash());
    }

    @Test void invalidStatesAndEmptyTargetSetsCannotActivate() {
        assertThrows(ResponseStatusException.class, () -> ReleaseTransitions.next("unknown", 2, 2, false, false));
        assertThrows(ResponseStatusException.class, () -> ReleaseTransitions.next("pending", 0, 0, true, false));
    }
}
