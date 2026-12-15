package com.autovoice.server.app;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.navigationcap.NavigationTrace;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.navigation.NavigationCandidateReplies;
import com.autovoice.server.navigation.NavigationDialogService;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** Compare the final dialog output with the exact slot values consumed by Android. */
class NavigationBaselineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T02:00:00Z"), ZoneOffset.UTC);

    @TestFactory List<DynamicTest> legacyTurns() throws Exception {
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
        var dialog = new NavigationDialogService(CLOCK, 60_000);
        var context = new SessionContext("baseline", "zh-CN", Map.of("taskDialogVersion", 1, "navigationSelectionId", ""));
        var fixtures = row.required("sourceFixtures").iterator();
        var tools = Map.of("maps_geo", new FunctionTool("maps_geo", "", "{}"),
                "maps_text_search", new FunctionTool("maps_text_search", "", "{}"));
        var bound = new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)
                .bind("https://offline.invalid", tools, (name, arguments) -> {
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
        var proposal = NavigationCandidateReplies.fromResolution(raw).orElseThrow();
        var delivered = dialog.complete(context, row.required("utterance").asText(),
                () -> CompletableFuture.completedFuture(proposal)).join();
        var ids = new HashMap<String, String>();
        assertReply(row.required("legacy"), delivered, ids);

        if (row.has("followUp")) {
            var turn = row.required("followUp");
            dialog.commit(context, delivered);
            String list = (String) delivered.intent().slots().get("selectionId").value();
            assertTrue(dialog.adoptExact(context, list));
            var withoutTask = new SessionContext("baseline", "zh-CN", Map.of());
            var selected = dialog.resolve(withoutTask, turn.required("utterance").asText()).orElseThrow();
            assertReply(turn.required("legacy"), selected, ids);
            assertEquals(turn.at("/legacy/serverRetainsList").booleanValue(), dialog.hasAdopted(context, list));
        }
    }

    private static void assertReply(JsonNode expected, Reply reply, Map<String, String> ids) throws IOException {
        var intent = reply.intent();
        assertEquals(expected.required("intent").asText(), intent == null ? "text" : intent.intent());
        if (intent == null) {
            assertEquals(expected.required("text").asText(), reply.speakText());
            return;
        }
        assertEquals("navigation", intent.domain());
        assertEquals(expected.required("source").asText(), intent.source());
        var actual = JSON.createObjectNode();
        for (var entry : intent.slots().entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue().value();
            if ("candidates".equals(key) || "stops".equals(key)) {
                actual.set(key, JSON.readTree((String) value));
            } else if ("selectionId".equals(key) || "candidateId".equals(key)) {
                var id = (String) value;
                assertFalse(id.isBlank());
                if ("choose_destination".equals(intent.intent())) ids.put(id, "list-1");
                assertTrue(ids.containsKey(id), "selection must refer to the adopted list");
                actual.put(key, ids.get(id));
            } else actual.set(key, JSON.valueToTree(value));
        }
        int index = 0;
        for (var candidate : actual.path("candidates")) {
            var id = candidate.required("candidateId").asText();
            assertFalse(id.isBlank());
            var alias = "poi-" + (++index);
            assertNull(ids.putIfAbsent(id, alias));
            ((ObjectNode) candidate).put("candidateId", alias);
            for (var evidence : candidate.path("conditionEvidence")) {
                Instant.parse(evidence.required("retrievedAt").asText());
                ((ObjectNode) evidence).put("retrievedAt", CLOCK.instant().toString());
            }
        }
        assertEquals(expected.required("slots"), actual);
    }
}
