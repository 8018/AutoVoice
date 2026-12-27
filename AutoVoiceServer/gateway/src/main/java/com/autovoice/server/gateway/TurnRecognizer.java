package com.autovoice.server.gateway;

import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.TurnContext;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Only validated candidates for this turn may enter gateway arbitration. */
@FunctionalInterface
public interface TurnRecognizer {
    TurnRecognizer NONE = (turnId, text, context) -> CompletableFuture.completedFuture(Optional.empty());

    CompletableFuture<Optional<NluHit>> validated(String turnId, String text, TurnContext context);
}
