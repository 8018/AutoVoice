package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplyCompatibilityTest {
    @Test void slotsCannotRetainMutableObjectsThroughErasedValueType() {
        assertThrows(IllegalArgumentException.class, () -> new SlotValue("number", new java.util.concurrent.atomic.AtomicInteger(), null));
        assertThrows(IllegalArgumentException.class, () -> new SlotValue("string", new byte[1], null));
        assertEquals(12, new SlotValue("number", 12, null).value());
    }

    @Test void audioCannotBeChangedThroughTheInputOrTheAccessor() {
        byte[] data = {1, 2};
        var reply = Reply.ofAudio("audio/wav", data);
        data[0] = 3;
        reply.data()[1] = 4;
        assertArrayEquals(new byte[] {1, 2}, reply.data());
        assertNull(Reply.ofText("hello").data());
    }

    @Test
    void sessionSnapshotAllowsNullAttributesAndRedactsPrivateData() throws Exception {
        var attrs = new HashMap<String, Object>();
        attrs.put("unset", null);
        attrs.put("private", "sensitive");
        var session = new SessionContext("s", "en", attrs, "private-owner", "secret-token", 1, 2, 3);
        attrs.clear();
        assertTrue(session.attrs().containsKey("unset"));
        assertThrows(UnsupportedOperationException.class, () -> session.attrs().clear());
        assertEquals("secret-token", session.withAttr("another", null).resumeToken());
        var printed = session + new ObjectMapper().writeValueAsString(session);
        assertFalse(printed.contains("sensitive") || printed.contains("secret-token") || printed.contains("private-owner"));
    }

    @Test
    void recordConstructorRejectsMismatchedOrUnselectableCandidates() {
        var intent = Intent.of("1.0", "test", "act", Map.of(), 1, "test", null);
        var candidate = SemanticCandidate.llm("t", new SemanticCandidate.Action("action", intent));
        assertThrows(IllegalArgumentException.class,
                () -> new Reply("text", "x", "x", null, null, null, null, candidate, null));
        var miss = SemanticCandidate.nlu("t", new SemanticCandidate.Miss());
        assertThrows(IllegalArgumentException.class,
                () -> new Reply("action", null, "ok", null, null, intent, null, miss, null));
        assertEquals(intent, candidate.reply("t", "ok").intent());
    }

    @Test void auditPublishedNavigationCannotBeMutatedByCaller() {
        var candidate = new HashMap<String,Object>();
        candidate.put("name","A");
        var stop = Map.<String,Object>of("stopId","s","candidates",List.of(candidate));
        var proposal = new Reply.NavigationProposal("turn",null,"RESOLVED","NAVIGATE",
                List.of(),List.of(),"ref",List.of(stop));
        var held=Reply.ofNavigation(proposal);
        var json=new ObjectMapper();
        var before=json.valueToTree(held.navigation());
        candidate.put("name","B");
        assertEquals(before,json.valueToTree(held.navigation()));
    }

    @Test void nestedWireContainersAreReadOnlyOnEveryBoundary() {
        var point = new HashMap<String, Object>();
        point.put("lat", 12.5);
        var candidates = new java.util.ArrayList<>(List.of(Map.of("point", point)));
        var stop = new HashMap<String, Object>();
        stop.put("candidates", candidates);
        var proposal = new Reply.NavigationProposal("turn", null, "RESOLVED", "NAVIGATE",
                List.of(), List.of(), "ref", List.of(stop));
        var telemetry = new com.autovoice.server.contracts.telemetry.TelemetryEvent("t", 1, "info", stop);
        var session = new SessionContext("s", "en", stop);
        point.clear();
        candidates.clear();
        stop.clear();
        assertThrows(UnsupportedOperationException.class, () -> proposal.stops().clear());
        for (var snapshot : List.of(proposal.stops().getFirst(), telemetry.payload(), session.attrs())) {
            var options = (List<?>) snapshot.get("candidates");
            var first = (Map<?, ?>) options.getFirst();
            var position = (Map<?, ?>) first.get("point");
            assertEquals(12.5, position.get("lat"));
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
            assertThrows(UnsupportedOperationException.class, options::clear);
            assertThrows(UnsupportedOperationException.class, first::clear);
            assertThrows(UnsupportedOperationException.class, position::clear);
        }
    }

    @Test void unsupportedOrRecursiveWireValuesCannotEscapeAsState() {
        var cycle = new HashMap<String, Object>();
        cycle.put("self", cycle);
        for (Object value : List.of(cycle, new byte[1], new StringBuilder(), new java.util.concurrent.atomic.AtomicLong()))
            assertThrows(IllegalArgumentException.class, () -> new Reply.NavigationProposal("turn", null,
                    "RESOLVED", "NAVIGATE", List.of(), List.of(), "ref", List.of(Map.of("field", value))));
    }

    @Test void intentAndCostSummaryRetainNoCallerCollections() {
        var slots = new HashMap<String, SlotValue>();
        var intent = Intent.of("1.0", "test", "test", slots, 1, "test", null);
        slots.put("x", SlotValue.bool(true));
        assertTrue(intent.slots().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> intent.slots().clear());
        var alerts = new java.util.ArrayList<String>();
        var summary = new com.autovoice.server.contracts.cost.CostLedger.Summary(
                "today", 1, 0, 0, null, null, 0, false, null, null, null, alerts);
        alerts.add("late");
        assertTrue(summary.alerts().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> summary.services().clear());
    }
}
