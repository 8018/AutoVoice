package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Authenticated Studio → isolated app contract. No endpoint, credential or grading assertions. */
public final class EvaluationContract {
    private EvaluationContract() {}

    public record Run<T>(String runId, String caseId, String variant, RuntimeManifest manifest, String prompt,
                      String input, T context, T history, String mode, T fixtures, String clock,
                      T modelTurns, Set<String> forbiddenTools, Set<String> allowedTools, int trial) {
        public Run {
            forbiddenTools = Set.copyOf(forbiddenTools);
            allowedTools = Set.copyOf(allowedTools);
        }
        public Run(String runId, String caseId, String variant, RuntimeManifest manifest, String prompt,
                   String input, T context, T history, String mode, T fixtures, String clock,
                   T modelTurns, Set<String> forbiddenTools, Set<String> allowedTools) {
            this(runId, caseId, variant, manifest, prompt, input, context, history, mode, fixtures, clock,
                    modelTurns, forbiddenTools, allowedTools, 0);
        }
    }

    public record Event<T>(String kind, int round, String source, String name, T data) {}
    public record Result<T>(String contentHash, List<String> requestHashes, List<Event<T>> events, T reply,
                         Map<String,Long> timings, String status, List<String> reasons) {}

    /** The manager looks up the immutable grant and connection by runId on every live read. */
    public record Read<T>(String runId, String source, String name, T arguments) {}
    public record ReadResult(String content, boolean error) {}
}
