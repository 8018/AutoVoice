package com.autovoice.server.app;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.navigationcap.NavigationTrace;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Preserve source ordering and input assertions without reconstructing legacy actions. */
class NavigationBaselineTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestFactory List<DynamicTest> historicalSearches() throws Exception {
        var tests = new ArrayList<DynamicTest>();
        try (var stream = getClass().getResourceAsStream("/navigation/baseline.json")) {
            for (var row : JSON.readTree(stream)) {
                tests.add(DynamicTest.dynamicTest(row.required("caseId").asText(), () -> replay(row)));
            }
        }
        assertEquals(6, tests.size());
        return tests;
    }

    private void replay(JsonNode row) throws Exception {
        var fixtures = row.required("sourceFixtures").iterator();
        var tools = Map.of("maps_geo", new FunctionTool("maps_geo", "", "{}"),
                "maps_text_search", new FunctionTool("maps_text_search", "", "{}"));
        var bound = new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)
                .bind("https://offline.invalid", tools, (name, arguments, gate) -> {
                    assertTrue(fixtures.hasNext(), () -> "unexpected source call " + name);
                    var fixture = fixtures.next();
                    assertEquals(fixture.required("name").asText(), name);
                    try {
                        assertEquals(fixture.required("keywords"), JSON.readTree(arguments).required("keywords"));
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                    return fixture.required("result").toString();
                });
        String raw = bound.execute(row.required("toolArgs").toString(), NavigationTrace.NONE);
        assertFalse(fixtures.hasNext(), "missing source call");
        var resolution = JSON.readTree(raw);
        assertTrue(resolution.path("destinations").isArray() || resolution.path("blocked").asBoolean(), raw);
        assertFalse(resolution.has("intent"));
        assertFalse(resolution.has("selectionId"));
    }
}
