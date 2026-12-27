package com.autovoice.server.contracts.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.autovoice.server.contracts.WireSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** D01b 统一事件字段契约:兼容构造、缺省归一化与敏感键判定。 */
class TelemetryEventFieldsTest {

    @Test
    void payloadOwnsTheSameOrderedNullableJsonAsWireSnapshot() {
        var child = new LinkedHashMap<String, Object>();
        child.put("z", null);
        child.put("a", java.math.BigDecimal.TEN);
        var items = new ArrayList<>(List.of(child));
        var source = Map.<String, Object>of("items", items);
        var expected = WireSnapshot.snapshot(source);
        var payload = new TelemetryEvent("stage", 1L, "info", source).payload();
        child.clear();
        items.clear();
        assertEquals(expected, payload);
        var array = (List<?>) payload.get("items");
        var nested = (Map<?, ?>) array.getFirst();
        assertEquals(List.of("z", "a"), List.copyOf(nested.keySet()));
        assertThrows(UnsupportedOperationException.class, nested::clear);
        assertThrows(UnsupportedOperationException.class, array::clear);
        assertThrows(UnsupportedOperationException.class, payload::clear);
    }

    @Test
    void payloadAndWireSnapshotHaveTheSameDepthLimit() {
        Object value = "leaf";
        for (int i = 1; i < 64; i++) value = List.of(value);
        var boundary = Map.of("value", value);
        assertEquals(WireSnapshot.snapshot(boundary), new TelemetryEvent("stage", 1L, "info", boundary).payload());
        var tooDeep = Map.<String, Object>of("nested", boundary);
        assertThrows(IllegalArgumentException.class, () -> WireSnapshot.snapshot(tooDeep));
        assertThrows(IllegalArgumentException.class, () -> new TelemetryEvent("stage", 1L, "info", tooDeep));
    }

    @Test
    void payloadRejectsTheSameInvalidValuesAsWireSnapshot() {
        var cycle = new ArrayList<Object>();
        cycle.add(cycle);
        for (var value : List.of(cycle, Map.of(1, "bad key"), new java.util.concurrent.atomic.AtomicLong())) {
            var source = Map.<String, Object>of("value", value);
            var expected = assertThrows(IllegalArgumentException.class, () -> WireSnapshot.snapshot(source));
            var actual = assertThrows(IllegalArgumentException.class,
                    () -> new TelemetryEvent("stage", 1L, "info", source));
            assertEquals(expected.getMessage(), actual.getMessage());
        }
    }

    @Test
    void legacyFourArgConstructorKeepsContextFieldsEmpty() {
        TelemetryEvent event =
            new TelemetryEvent("asr", 42L, "info", Map.of("mode", "streaming"));
        assertEquals("", event.subject());
        assertEquals("", event.session());
        assertEquals("", event.turn());
        assertEquals("", event.request());
        assertEquals("", event.configVersion());
        assertEquals("", event.result());
        assertEquals("", event.reason());
        assertEquals("", event.sessionId());
        assertEquals("", event.recordId());
        assertEquals(null, event.seq());
    }

    @Test
    void contextFieldsCarryUnifiedIdentityChain() {
        TelemetryEvent event = new TelemetryEvent(
            "semantic_accepted", 42L, "info", Map.of(),
            "device-a", "session-1", "turn-7", "req-9", "cfg-3", "applied", "cloud_won");
        assertEquals("device-a", event.subject());
        assertEquals("session-1", event.session());
        assertEquals("turn-7", event.turn());
        assertEquals("req-9", event.request());
        assertEquals("cfg-3", event.configVersion());
        assertEquals("applied", event.result());
        assertEquals("cloud_won", event.reason());
    }

    @Test
    void nullContextAndPayloadAreNormalized() {
        TelemetryEvent event = new TelemetryEvent("stage", 1L, "info", null, null, null, null, null, null, null, null);
        assertEquals(Map.of(), event.payload());
        assertEquals("", event.subject());
        assertEquals("", event.reason());
        assertEquals("", event.sessionId());
        assertEquals("", event.recordId());
        assertEquals(null, event.seq());
    }

    @Test
    void wireIdentityIsOptionalForLegacyEventsAndPreservedWhenPresent() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        TelemetryEvent legacy = mapper.readValue(
            "{\"stage\":\"vad\",\"tsMs\":1,\"level\":\"info\",\"payload\":{\"bytes\":2}}",
            TelemetryEvent.class);
        assertEquals("", legacy.sessionId());
        assertEquals("", legacy.recordId());
        assertEquals(null, legacy.seq());

        TelemetryEvent modern = mapper.readValue(
            "{\"stage\":\"vad\",\"tsMs\":1,\"level\":\"info\",\"payload\":{},"
                + "\"sessionId\":\"session-1\",\"recordId\":\"record-1\",\"seq\":7}",
            TelemetryEvent.class);
        assertEquals("session-1", modern.sessionId());
        assertEquals("record-1", modern.recordId());
        assertEquals(7L, modern.seq());
        TelemetryEvent rebound = modern.withIdentity("session-2", "record-2", 8L);
        assertEquals("session-2", rebound.sessionId());
        assertEquals("record-2", rebound.recordId());
        assertEquals(8L, rebound.seq());
    }
}
