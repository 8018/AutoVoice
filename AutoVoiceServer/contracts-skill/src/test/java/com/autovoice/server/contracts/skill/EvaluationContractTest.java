package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EvaluationContractTest {
    @Test void resultOwnsAllCollectionsAndEventPayloads() {
        var hashes = new ArrayList<>(List.of("a"));
        var data = new ArrayList<>(List.of("b"));
        var events = new ArrayList<Event<List<String>>>();
        events.add(new Event<>("observed", 1, "src", "name", data));
        var timings = new HashMap<>(Map.of("latency", 7L));
        var result = new Result<>("id", hashes, events, data, timings, "ok", hashes);
        hashes.clear();
        data.clear();
        events.clear();
        timings.clear();
        assertEquals(List.of("a"), result.requestHashes());
        assertEquals(List.of("a"), result.reasons());
        assertEquals(List.of("b"), result.events().getFirst().data());
        assertEquals(List.of("b"), result.reply());
        result.reply().clear();
        assertEquals(List.of("b"), result.reply());
        var inferred = new Event<>("observed", 1, "src", "name", new ArrayList<>(List.of("c")));
        inferred.data().clear();
        assertEquals(List.of("c"), inferred.data());
        assertEquals(Map.of("latency", 7L), result.timings());
        assertThrows(UnsupportedOperationException.class, result.events()::clear);
        assertThrows(UnsupportedOperationException.class, result.timings()::clear);
        assertThrows(IllegalArgumentException.class, () -> new Event<>("k", 1, "", "", new Date()));
    }

    @Test void productionJsonTreesDetachedOnInputAndRead() throws Exception {
        var mapper = new ObjectMapper();
        var value = mapper.createObjectNode().put("value", 1);
        var run = new Run<JsonNode>("id", "", "", null, "", "", value, value, "", value, "", value, Set.of(), Set.of());
        var read = new Read<JsonNode>("id", "", "", value);
        var event = new Event<JsonNode>("", 1, "", "", value);
        var result = new Result<JsonNode>("id", List.of(), List.of(event), value, Map.of(), "ok", List.of());
        value.removeAll();
        for (int i = 0; i < 2; i++)
            for (var snapshot : List.of(run.context(), run.history(), run.fixtures(), run.modelTurns(),
                    read.arguments(), event.data(), result.reply())) {
                assertEquals(1, snapshot.get("value").intValue());
                ((ObjectNode) snapshot).removeAll();
            }
        assertEquals(1, mapper.readTree(mapper.writeValueAsBytes(result)).at("/events/0/data/value").intValue());
    }
}
