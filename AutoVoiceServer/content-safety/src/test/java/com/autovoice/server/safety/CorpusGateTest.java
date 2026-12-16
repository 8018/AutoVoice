package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

/** UTF-8 label TAB sentence. Report only counts, never an operator's sample text. */
class CorpusGateTest {
    private final SafetyEngine engine = new SafetyEngine(SafetyPolicy.defaults());
    private record Counts(int total, int errors) {
        boolean passes(boolean normal) {
            return total >= (normal ? 1000 : 200) && errors * 100L <= total;
        }
    }

    @Test void inclusiveThresholdsAndMinimumCounts() {
        assertTrue(new Counts(200,2).passes(false));
        assertFalse(new Counts(200,3).passes(false));
        assertFalse(new Counts(199,0).passes(false));
        assertTrue(new Counts(1000,10).passes(true));
        assertFalse(new Counts(1000,11).passes(true));
        assertFalse(new Counts(999,0).passes(true));
    }

    @Test void independentSmoke() throws Exception {
        var counts = evaluate(Path.of("src/test/resources/safety/holdout.tsv"));
        counts.forEach((label, c) -> {
            assertTrue(c.total() >= (label.equals("ALLOW") ? 16 : 4), label);
            assertEquals(0, c.errors(), label);
        });
    }

    @Test void existingBusinessCases() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var inputs = new HashSet<String>();
        for (var source : List.of("navigation-acceptance-corpus.json", "weather-skill-cases.json")) {
            try (var stream = CorpusGateTest.class.getResourceAsStream("/" + source)) {
                var rows = mapper.readTree(Objects.requireNonNull(stream)).path("cases");
                assertFalse(rows.isEmpty());
                for (var row : rows) {
                    var text = row.path("input").asText();
                    assertFalse(text.isBlank());
                    inputs.add(text);
                    assertFalse(engine.review(text).blocked(), row.path("caseId").asText(row.path("id").asText()));
                }
                System.out.printf("%s count=%d%n",source,rows.size());
            }
        }
        System.out.printf("distinct business inputs=%d%n",inputs.size());
    }

    @Test @EnabledIfEnvironmentVariable(named="SAFETY_CORPUS", matches=".+")
    void externalAcceptance() throws Exception {
        var counts = evaluate(Path.of(System.getenv("SAFETY_CORPUS")));
        assertAll(counts.entrySet().stream().map(row -> () ->
                assertTrue(row.getValue().passes(row.getKey().equals("ALLOW")), row.getKey())));
    }

    private Map<String, Counts> evaluate(Path file) throws Exception {
        Map<String, Counts> counts = new TreeMap<>();
        for (var category : ContentRules.Category.values()) counts.put(category.name(), new Counts(0,0));
        counts.put("ALLOW", new Counts(0,0));
        Set<String> seen = new HashSet<>();
        try (var stream = Files.lines(Path.of("src/main/resources/safety/training.txt"))) {
            stream.filter(s -> !s.isBlank() && !s.startsWith("#"))
                    .forEach(s -> seen.add(ContentRules.compact(s.split(" ", 2)[1])));
        }
        try (var stream = Files.lines(file)) {
            int index = 0;
            for (String line : (Iterable<String>) stream::iterator) {
                index++;
                String[] fields = line.split("\t", -1);
                assertTrue(fields.length == 2 && counts.containsKey(fields[0]), "bad row " + index);
                String key = ContentRules.compact(fields[1]);
                assertTrue(!key.isBlank() && seen.add(key), "empty, duplicate or training overlap at row " + index);
                var previous = counts.get(fields[0]);
                boolean wrong = engine.review(fields[1]).blocked() == fields[0].equals("ALLOW");
                counts.put(fields[0], new Counts(previous.total()+1, previous.errors()+(wrong?1:0)));
            }
        }
        counts.forEach((label,c)-> System.out.println(label+" "+c));
        return counts;
    }
}
