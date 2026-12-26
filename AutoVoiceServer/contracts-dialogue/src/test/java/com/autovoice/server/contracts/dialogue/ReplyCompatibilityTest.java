package com.autovoice.server.contracts.dialogue;

import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplyCompatibilityTest {
    @Test void serializationMetadataPreservesWireOmissions() throws Exception {
        var mapper = new ObjectMapper();
        var slot = SlotValue.number(1);
        var encoded = mapper.writeValueAsBytes(slot);
        assertFalse(mapper.readTree(encoded).has("unit"));
        assertEquals(slot, mapper.readValue(encoded, SlotValue.class));
        var command = new DialogueProposal.Command("id", "NAVIGATE",
                new DialogueProposal.Destination("label", 1, 2, DialogueProposal.CoordinateSystem.WGS84));
        assertFalse(mapper.valueToTree(command).has("waypoints"));
    }

    @Test void sessionDetachesMutableLeavesAndAcceptsOnlyExplicitHandles() {
        byte[] data = {1};
        var tree = new ObjectMapper().createObjectNode().put("v", 1);
        var session = new SessionContext("id", "zh", Map.of("nested", List.of(data, tree)));
        data[0] = 2;
        tree.put("v", 2);
        for (int i = 0; i < 2; i++) {
            var nested = (List<?>) session.attrs().get("nested");
            byte[] bytes = (byte[]) nested.getFirst();
            assertEquals(1, bytes[0]);
            bytes[0] = 3;
            var object = (com.fasterxml.jackson.databind.node.ObjectNode) nested.getLast();
            assertEquals(1, object.path("v").intValue());
            object.put("v", 3);
        }
        var handle = new SessionContext.Attribute() {};
        assertSame(handle, session.withAttr("port", handle).attrs().get("port"));
        for (Object value : List.of(new java.util.Date(), new StringBuilder(), new Object(), new java.util.Random(),
                new java.util.concurrent.atomic.AtomicInteger(), List.of(handle)))
            assertThrows(IllegalArgumentException.class, () -> session.withAttr("key", value));
    }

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
        assertThrows(IllegalArgumentException.class, () -> Reply.fromCandidate(candidate, "stale", "ok"));
        assertThrows(IllegalArgumentException.class, () -> Reply.fromCandidate(miss, "t", "ok"));
        assertEquals(intent, Reply.fromCandidate(candidate, "t", "ok").intent());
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

    @Test void intentRetainsNoCallerCollections() {
        var slots = new HashMap<String, SlotValue>();
        var intent = Intent.of("1.0", "test", "test", slots, 1, "test", null);
        slots.put("x", SlotValue.bool(true));
        assertTrue(intent.slots().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> intent.slots().clear());
    }
}
