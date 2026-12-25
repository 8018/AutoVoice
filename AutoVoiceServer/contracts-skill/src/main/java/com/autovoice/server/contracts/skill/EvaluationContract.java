package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Authenticated Studio → isolated app contract. No endpoint, credential or grading assertions. */
public final class EvaluationContract {
    private EvaluationContract() {}

    public record Run(String runId, String caseId, String variant, RuntimeManifest manifest, String prompt,
                      String input, JsonNode context, JsonNode history, String mode, JsonNode fixtures, String clock,
                      JsonNode modelTurns, Set<String> forbiddenTools, Set<String> allowedTools, int trial) {
        public Run {
            forbiddenTools = Set.copyOf(forbiddenTools);
            allowedTools = Set.copyOf(allowedTools);
        }
        public Run(String runId, String caseId, String variant, RuntimeManifest manifest, String prompt,
                   String input, JsonNode context, JsonNode history, String mode, JsonNode fixtures, String clock,
                   JsonNode modelTurns, Set<String> forbiddenTools, Set<String> allowedTools) {
            this(runId, caseId, variant, manifest, prompt, input, context, history, mode, fixtures, clock,
                    modelTurns, forbiddenTools, allowedTools, 0);
        }
    }

    public record Event(String kind, int round, String source, String name, JsonNode data) {}
    public record Result(String contentHash, List<String> requestHashes, List<Event> events, JsonNode reply,
                         Map<String,Long> timings, String status, List<String> reasons) {}

    /** The manager looks up the immutable grant and connection by runId on every live read. */
    public record Read(String runId, String source, String name, JsonNode arguments) {}
    public record ReadResult(String content, boolean error) {}
}
