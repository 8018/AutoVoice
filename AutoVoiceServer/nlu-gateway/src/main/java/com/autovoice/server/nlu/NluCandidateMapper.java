package com.autovoice.server.nlu;

import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.climate.ClimateIntent;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SemanticCandidate.Code;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpTimeoutException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

final class NluCandidateMapper {
    private static final ObjectMapper JSON = new ObjectMapper();

    static Optional<NluHit> decode(String text, String response) {
        try {
            // Strict parsing must run before treating an empty object as a miss.
            var intent = ClimateIntent.decode(response);
            if (intent.isPresent()) return Optional.of(new NluHit(text, intent.get()));
            var body = JSON.readTree(response);
            if (body.isObject() && body.isEmpty()) return Optional.empty();
            throw new IllegalArgumentException("invalid NLU result");
        } catch (java.io.IOException malformed) {
            throw new IllegalArgumentException(malformed);
        }
    }

    static CompletableFuture<SemanticCandidate> adapt(String turnId, String text,
            CompletableFuture<Optional<NluHit>> response) {
        return response.handle((hit, failure) -> {
            if (failure != null) {
                while (failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null)
                    failure = failure.getCause();
                Code code = failure instanceof HttpTimeoutException || failure instanceof TimeoutException ? Code.timeout
                        : failure instanceof IllegalArgumentException ? Code.invalid_result : Code.unavailable;
                return SemanticCandidate.nlu(turnId, new SemanticCandidate.Error(code));
            }
            if (hit.isEmpty()) return SemanticCandidate.nlu(turnId, new SemanticCandidate.Miss());
            var intent = hit.get().intent();
            try {
                if (!text.equals(hit.get().text()) || intent == null) throw new IllegalArgumentException();
                if ("climate".equals(intent.domain()) && "set_temperature".equals(intent.intent())) {
                    if (intent.slots() == null) throw new IllegalArgumentException();
                    intent = ClimateIntent.normalizeTarget(intent).orElseThrow(IllegalArgumentException::new);
                }
                var action = SemanticPolicy.action(intent);
                boolean allowed = switch (intent.domain()) {
                    case "climate" -> switch (intent.intent()) {
                        case "apply" -> {
                            if (!ClimateIntent.validSlots(intent.slots())) throw new IllegalArgumentException();
                            yield true;
                        }
                        case "power_on", "power_off" -> intent.slots().isEmpty();
                        default -> false;
                    };
                    case "window" -> "power_on".equals(intent.intent()) || "power_off".equals(intent.intent());
                    case "navigation" -> "stop_navigation".equals(intent.intent())
                            && com.autovoice.server.businesscatalog.DialogueControlNlu.understand(text)
                                    .filter(hitIntent -> "stop_navigation".equals(hitIntent.intent())).isPresent();
                    case "conversation" -> "exit_dialogue".equals(intent.intent());
                    default -> false;
                };
                if (!allowed) return SemanticCandidate.nlu(turnId, new SemanticCandidate.Error(Code.unsupported));
                return SemanticCandidate.nlu(turnId, action);
            } catch (IllegalArgumentException invalid) {
                return SemanticCandidate.nlu(turnId, new SemanticCandidate.Error(Code.invalid_result));
            }
        });
    }
}
