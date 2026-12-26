package com.autovoice.server.nlu;

import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.businesscatalog.TurnMessages;

import com.autovoice.server.climate.ClimateIntent;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.TurnContext;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SemanticCandidate.Code;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

@FunctionalInterface
public interface NluService {
    NluService NONE = text -> CompletableFuture.completedFuture(Optional.empty());

    CompletableFuture<Optional<NluHit>> recognize(String text);

    default CompletableFuture<SemanticCandidate> candidate(String turnId, String text) {
        return adapt(turnId, text, recognize(text));
    }

    /** Resolve device-owned answers locally. Do not forward private context to the text-only NLU. */
    default CompletableFuture<Optional<NluHit>> validated(String turnId, String text, TurnContext turn) {
        if (turn != null && TurnMessages.deviceNavigationAnswer(turn, turnId, text))
            return CompletableFuture.completedFuture(Optional.empty());
        return validated(turnId, text);
    }

    default CompletableFuture<Optional<NluHit>> validated(String turnId, String text) {
        if (turnId == null || turnId.isBlank()) return NONE.recognize(text);
        return candidate(turnId, text).thenApply(c -> c.hit(turnId, text));
    }

    private static CompletableFuture<SemanticCandidate> adapt(String turnId, String text,
            CompletableFuture<Optional<NluHit>> response) {
        return response.handle((hit, failure) -> {
            if (failure != null) {
                while (failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null)
                    failure = failure.getCause();
                Code code = failure instanceof HttpTimeoutException ? Code.timeout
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

    static NluService rex(URI endpoint, long timeoutMs) {
        var timeout = Duration.ofMillis(timeoutMs);
        var client = HttpClient.newBuilder().connectTimeout(timeout).version(HttpClient.Version.HTTP_1_1).build();
        var json = new ObjectMapper();
        var capacity = new Semaphore(2);
        NluService upstream = text -> {
            if (text == null || text.isBlank() || text.length() > 96)
                return NONE.recognize(text);
            if (!capacity.tryAcquire()) return CompletableFuture.failedFuture(new IllegalStateException("busy"));
            try {
                var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("text", text))))
                        .build();
                return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .handle((response, error) -> {
                            capacity.release();
                            if (error != null) throw new java.util.concurrent.CompletionException(error);
                            if (response.statusCode() != 200) throw new IllegalStateException("NLU unavailable");
                            try {
                                var body = json.readTree(response.body());
                                if (body.isObject() && body.isEmpty()) return Optional.<NluHit>empty();
                                return Optional.of(new NluHit(text, ClimateIntent.decode(response.body())
                                        .orElseThrow(IllegalArgumentException::new)));
                            } catch (java.io.IOException malformed) {
                                throw new IllegalArgumentException(malformed);
                            }
                        });
            } catch (Exception e) {
                capacity.release();
                return CompletableFuture.failedFuture(e);
            }
        };
        return new NluService() {
            public CompletableFuture<Optional<NluHit>> recognize(String text) {
                return upstream.recognize(text).exceptionally(error -> Optional.empty());
            }
            public CompletableFuture<SemanticCandidate> candidate(String turnId, String text) {
                return upstream.candidate(turnId, text);
            }
        };
    }
}
