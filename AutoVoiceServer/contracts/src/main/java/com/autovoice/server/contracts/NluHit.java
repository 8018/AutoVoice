package com.autovoice.server.contracts;

/** Validated semantic candidate with its original final ASR text. */
public record NluHit(String text, Intent intent, SemanticCandidate candidate) {
    public NluHit(String text, Intent intent) { this(text, intent, null); }

    public NluHit {
        if (candidate != null && (candidate.origin() != SemanticCandidate.Origin.cloud_nlu
                || !(candidate.result() instanceof SemanticCandidate.Action action)
                || !action.intent().equals(intent))) throw new IllegalArgumentException("inconsistent NLU hit");
    }
}
