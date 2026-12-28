package com.autovoice.server.nlu;

import com.autovoice.server.businesscatalog.TurnMessages;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.TurnContext;
import java.net.URI;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

@FunctionalInterface
public interface NluService {
    NluService NONE = text -> CompletableFuture.completedFuture(Optional.empty());

    CompletableFuture<Optional<NluHit>> recognize(String text);

    default CompletableFuture<SemanticCandidate> candidate(String turnId, String text) {
        return NluCandidateMapper.adapt(turnId, text, recognize(text));
    }

    /** Resolve device-owned answers locally. Do not forward private context to the text-only NLU. */
    default CompletableFuture<Optional<NluHit>> validated(String turnId, String text, TurnContext turn) {
        if (turn != null && TurnMessages.deviceNavigationAnswer(turn, turnId, text))
            return CompletableFuture.completedFuture(Optional.empty());
        return validated(turnId, text);
    }

    default CompletableFuture<Optional<NluHit>> validated(String turnId, String text) {
        if (turnId == null || turnId.isBlank()) return NONE.recognize(text);
        var response = candidate(turnId, text);
        var validated = response.thenApply(c -> c.hit(turnId, text));
        validated.whenComplete((hit, error) -> {
            if (validated.isCancelled()) response.cancel(true);
        });
        return validated;
    }

    static NluService rex(URI endpoint, long timeoutMs) {
        return new RexHttpClient(endpoint, timeoutMs);
    }
}
