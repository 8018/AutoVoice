package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Authenticated Studio → isolated app contract. No endpoint, credential or grading assertions. */
public final class EvaluationContract {
    private EvaluationContract() {}

    /** T is a JSON tree, scalar or List/Map view. Detach mutable leaves on both boundaries. */
    @SuppressWarnings("unchecked")
    private static <T> T snapshot(T data) {
        Object copy = DialogueJson.snapshotData(data);
        // var can infer a concrete mutable type. Preserve it while still detaching each read.
        if (data instanceof java.util.ArrayList<?>) copy = new java.util.ArrayList<>((List<?>) copy);
        if (data instanceof java.util.HashMap<?, ?>) copy = new java.util.LinkedHashMap<>((Map<?, ?>) copy);
        if (data instanceof java.util.HashSet<?>) copy = new java.util.LinkedHashSet<>((Set<?>) copy);
        return (T) copy;
    }

    public record Run<T>(String runId, String caseId, String variant, RuntimeManifest manifest, String prompt,
                      String input, T context, T history, String mode, T fixtures, String clock,
                      T modelTurns, Set<String> forbiddenTools, Set<String> allowedTools, int trial) {
        @Override public T context() { return snapshot(context); }
        @Override public T history() { return snapshot(history); }
        @Override public T fixtures() { return snapshot(fixtures); }
        @Override public T modelTurns() { return snapshot(modelTurns); }
        public Run {
            context = snapshot(context);
            history = snapshot(history);
            fixtures = snapshot(fixtures);
            modelTurns = snapshot(modelTurns);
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

    public record Event<T>(String kind, int round, String source, String name, T data) {
        @Override public T data() { return snapshot(data); }
        public Event {
            data = snapshot(data);
        }
    }
    public record Result<T>(String contentHash, List<String> requestHashes, List<Event<T>> events, T reply,
                         Map<String,Long> timings, String status, List<String> reasons) {
        @Override public T reply() { return snapshot(reply); }
        public Result {
            requestHashes = List.copyOf(requestHashes);
            events = List.copyOf(events);
            timings = Map.copyOf(timings);
            reasons = List.copyOf(reasons);
            reply = snapshot(reply);
        }
    }

    /** The manager looks up the immutable grant and connection by runId on every live read. */
    public record Read<T>(String runId, String source, String name, T arguments) {
        @Override public T arguments() { return snapshot(arguments); }
        public Read {
            arguments = snapshot(arguments);
        }
    }
    public record ReadResult(String content, boolean error) {}
}
