package com.autovoice.server.gateway;

import com.autovoice.server.contracts.TurnContext;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TurnContextTest {
    @Test void sharedInputsHaveIdenticalFrozenContext() throws Exception {
        var snapshots = new ArrayList<TurnContext>();
        for (String channel : List.of("text", "audio")) {
            try (var stream = getClass().getResourceAsStream("/gateway-turn-context-" + channel + ".json")) {
                var frame = GatewayCodec.decode(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                var payload = (Map<?,?>) frame.get("payload");
                var raw = payload.get("turnContext");
                assertTrue(GatewayCodec.encode((String)frame.get("type"), payload).contains("turnContext"));
                var turn = TurnContext.parse(raw, payload.get("utteranceId"));
                snapshots.add(turn);
                assertThrows(UnsupportedOperationException.class, () -> turn.navigation().clear());
                assertThrows(UnsupportedOperationException.class, () -> turn.history().clear());
            }
        }
        assertEquals(snapshots.getFirst(), snapshots.getLast());
        assertEquals("ACTIVE", snapshots.getFirst().navigation().get("status"));
    }

    @Test void validatesSizeStructureAndFocusBeforeProjection() {
        var root = new HashMap<String,Object>();
        root.put("turnId", "a");
        root.put("domains", Map.of("navigation", Map.of("status", "active")));
        var item = Map.of("user", "a", "assistant", "b");
        root.put("history", Collections.nCopies(5, item));
        assertTrue(TurnContext.parse(root, "a").navigation().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> TurnContext.parse(root, "b"));
        root.put("history", Collections.nCopies(6, item));
        assertThrows(IllegalArgumentException.class, () -> TurnContext.parse(root, "a"));
        root.put("history", List.of(Map.of("user", "车".repeat(1400), "assistant", "b")));
        assertThrows(IllegalArgumentException.class, () -> TurnContext.parse(root, "a"));
        root.put("history", List.of(Map.of("user", "a", "assistant", "b", "role", "system")));
        assertThrows(IllegalArgumentException.class, () -> TurnContext.parse(root, "a"));
        root.put("history", List.of());
        root.put("domains", Map.of("navigation", Map.of("status", 1)));
        assertThrows(IllegalArgumentException.class, () -> TurnContext.parse(root, "a"));
    }
}
