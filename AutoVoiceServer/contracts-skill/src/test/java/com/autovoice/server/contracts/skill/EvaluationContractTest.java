package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EvaluationContractTest {

    @Test void builtInVehicleHasOnlyTheApprovedWindowBinding() {
        var source = DeviceActionCatalog.vehicleSource();
        assertEquals("builtin-vehicle", source.id());
        assertEquals(1, source.revision());
        assertEquals("device_action", source.kind());
        var tool = DeviceActionCatalog.find(source.id(), "car_control").orElseThrow();
        assertEquals(List.of(tool), source.tools());
        assertEquals("控制车窗", tool.description());
        assertEquals(com.autovoice.server.contracts.tools.ToolExecutionTraits.APPROVED_COMMIT, tool.executionTraits());
        assertEquals("""
                {"type":"object","properties":{"domain":{"type":"string","enum":["window"]},"action":{"type":"string","enum":["power_on","power_off"]}},"required":["domain","action"]}
                """.strip(), tool.parametersJson());
        assertTrue(DeviceActionCatalog.matches(source.id(), tool));
        assertTrue(DeviceActionCatalog.allowsVehicleBinding("car_control", tool.name(), 1));
        assertFalse(DeviceActionCatalog.allowsVehicleBinding("car_control", tool.name(), 2));
        assertFalse(DeviceActionCatalog.allowsVehicleBinding("other", tool.name(), 1));
        assertFalse(DeviceActionCatalog.allowsVehicleBinding("car_control", "exit_dialogue", 1));
        assertTrue(DeviceActionCatalog.find("other", tool.name()).isEmpty());
    }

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

    @Test void concreteTypesAndMutableLeavesArePreservedAtEveryDepth() {
        var bytes = new byte[]{7};
        var map = new TreeMap<>(Map.of("v", bytes));
        var list = new LinkedList<>(List.of(map));
        var event = new Event<>("test", 1, "", "", list);
        var result = new Result<>("id", List.of(), List.of(event), list, Map.of(), "ok", List.of());
        var run = new Run<>("id", "", "", null, "", "", list, list, "", list, "", list, Set.of(), Set.of());
        var read = new Read<>("id", "", "", map);
        list.clear();
        map.clear();
        bytes[0] = 0;
        for (int i = 0; i < 2; i++) {
            TreeMap<String, byte[]> args = read.arguments();
            assertEquals(7, args.get("v")[0]);
            args.get("v")[0] = 2;
            args.clear();
            for (LinkedList<TreeMap<String, byte[]>> values : List.of(event.data(), result.reply(), run.context(),
                    run.history(), run.fixtures(), run.modelTurns(), result.events().getFirst().data())) {
                TreeMap<String, byte[]> child = values.getFirst();
                assertEquals(7, child.get("v")[0]);
                child.get("v")[0] = 3;
                child.clear();
                values.clear();
            }
        }
    }

    @Test void rejectUnsupportedTypesBeforeAnyTypedAccessorAndBoundCycles() {
        class CustomList extends LinkedList<String> {}
        assertThrows(IllegalArgumentException.class, () -> new Read<>("", "", "", new CustomList()));
        assertThrows(IllegalArgumentException.class, () -> new Event<>("", 0, "", "", List.of(new CustomList())));
        var cycle = new ArrayList<>();
        cycle.add(cycle);
        assertThrows(IllegalArgumentException.class, () -> new Event<>("", 0, "", "", cycle));
        assertThrows(IllegalArgumentException.class, () -> new Read<>("", "", "", new TreeMap<>(String.CASE_INSENSITIVE_ORDER)));
    }
}
