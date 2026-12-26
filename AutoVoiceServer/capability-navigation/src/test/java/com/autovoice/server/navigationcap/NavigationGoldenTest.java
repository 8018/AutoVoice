package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import static org.junit.jupiter.api.Assertions.*;

class NavigationGoldenTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Call(String tool, JsonNode args, String value, String error) {}
    record Case(String id, int schema, JsonNode args, List<Call> calls, JsonNode result) {}
    record Baseline(FunctionTool tool, List<Map<String,FunctionTool>> schemas, List<Case> cases) {}

    private static JsonNode normalized(JsonNode result) {
        for (var parent : result.findParents("retrievedAt")) {
            java.time.Instant.parse(parent.get("retrievedAt").asText());
            ((com.fasterxml.jackson.databind.node.ObjectNode) parent).put("retrievedAt", "<instant>");
        }
        return result;
    }

    @org.junit.jupiter.api.Test void smallerRecallBudgetLosesTheSixthAirportResult() throws Exception {
        var baseline = JSON.readValue(getClass().getResource("/navigation-facade-golden.json"), Baseline.class);
        var row = baseline.cases.stream().filter(r -> r.id.startsWith("airportRecallDoesNotLose")).findFirst().orElseThrow();
        var reduced = new NavigationSearchPolicy(5, 5, 25, 5000, 50000, 400, 1000);
        var facade = new NavigationToolFacade(baseline.schemas.get(row.schema), (name, args) -> {
            // Reduced recall also reduces the number of reverse-geocodes.
            return row.calls.stream().filter(call -> call.tool.equals(name)).findFirst().orElseThrow().value;
        }, true, reduced);
        var actual = JSON.readTree(facade.resolve(row.args.toString()));
        assertEquals(2, row.result.at("/destinations/0/candidates").size());
        assertEquals(1, actual.at("/destinations/0/candidates").size());
    }

    @TestFactory List<DynamicTest> replay() throws Exception {
        var baseline = JSON.readValue(getClass().getResource("/navigation-facade-golden.json"), Baseline.class);
        assertEquals(baseline.tool, NavigationToolFacade.TOOL);
        assertEquals(79, baseline.cases.size());
        return baseline.cases.stream().map(row -> DynamicTest.dynamicTest(row.id, () -> {
            var calls = row.calls.iterator();
            var facade = new NavigationToolFacade(baseline.schemas.get(row.schema), (name, args) -> {
                assertTrue(calls.hasNext(), "unexpected call " + name);
                var expected = calls.next();
                assertEquals(expected.tool, name);
                try { assertEquals(expected.args, JSON.readTree(args)); }
                catch (java.io.IOException e) { throw new AssertionError(e); }
                if (expected.error != null) throw new com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure(expected.error);
                return expected.value;
            }, () -> 0L, ms -> {});
            assertEquals(normalized(row.result), normalized(JSON.readTree(facade.resolve(row.args.toString()))));
            assertFalse(calls.hasNext(), "missing source call");
        })).toList();
    }
}
