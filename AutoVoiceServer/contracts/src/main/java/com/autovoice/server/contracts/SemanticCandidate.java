package com.autovoice.server.contracts;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Internal final result. Never deserialize origin or turn identity from model output. */
public record SemanticCandidate(String version, String turnId, Origin origin, Result result) {
    public enum Origin { cloud_nlu, cloud_llm, device_command }
    public enum Code { timeout, unavailable, invalid_result, unsupported, ambiguous }
    public sealed interface Result permits Action, Text, Miss, Error {}

    public record Action(String kind, Intent intent) implements Result {
        public Action {
            if (!"action".equals(kind) || !"1.0".equals(intent.schemaVersion())
                    || intent.domain() == null || intent.domain().isBlank() || intent.isUnknown()
                    || intent.intent() == null || intent.intent().isBlank() || "unknown".equals(intent.intent())
                    || !(intent.confidence() >= 0 && intent.confidence() <= 1)
                    || intent.slots() == null || intent.slots().entrySet().stream()
                    .anyMatch(e -> e.getKey() == null || e.getValue() == null))
                throw new IllegalArgumentException("invalid intent");
            if (("window".equals(intent.domain()) || "conversation".equals(intent.domain())
                    || ("navigation".equals(intent.domain()) && "stop_navigation".equals(intent.intent())))
                    && !intent.slots().isEmpty()) throw new IllegalArgumentException("unexpected slots");
            intent = Intent.of(intent.schemaVersion(), intent.domain(), intent.intent(), Map.copyOf(intent.slots()),
                    intent.confidence(), intent.source(), intent.rawSemantic());
        }
    }
    public record Text(String kind, String text) implements Result {
        public Text {
            if (!("answer".equals(kind) || "clarify".equals(kind)) || text == null || text.isBlank())
                throw new IllegalArgumentException("invalid semantic text");
        }
    }
    public record Miss() implements Result {
        @com.fasterxml.jackson.annotation.JsonProperty public String kind() { return "miss"; }
    }
    public record Error(Code code) implements Result {
        public Error { Objects.requireNonNull(code); }
        @com.fasterxml.jackson.annotation.JsonProperty public String kind() { return "error"; }
    }

    public SemanticCandidate {
        if (!"1.0".equals(version) || turnId == null || turnId.isBlank())
            throw new IllegalArgumentException("missing turn or unsupported semantic version");
        Objects.requireNonNull(origin);
        Objects.requireNonNull(result);
        if (result instanceof Action a && "navigation".equals(a.intent().domain())
                && "stop_navigation".equals(a.intent().intent()) && origin == Origin.cloud_llm)
            throw new IllegalArgumentException("unregistered stop tool");
        if (result instanceof Action a && "climate".equals(a.intent().domain()) && origin != Origin.cloud_nlu)
            throw new IllegalArgumentException("unsupported climate provider");
    }

    public static SemanticCandidate nlu(String turnId, Result result) {
        return new SemanticCandidate("1.0", turnId, Origin.cloud_nlu, result);
    }

    public static SemanticCandidate llm(String turnId, Result result) {
        return new SemanticCandidate("1.0", turnId, Origin.cloud_llm, result);
    }

    public Optional<NluHit> hit(String expectedTurn, String transcript) {
        if (origin != Origin.cloud_nlu || !turnId.equals(expectedTurn) || !(result instanceof Action action))
            return Optional.empty();
        return Optional.of(new NluHit(transcript, action.intent(), this));
    }

    /** Only final, selectable results may enter the legacy reply channel. */
    public Reply reply(String expectedTurn, String speakText) {
        if (!turnId.equals(expectedTurn)) throw new IllegalArgumentException("stale candidate");
        return Reply.fromCandidate(this, speakText);
    }
}
