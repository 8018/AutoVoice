package com.autovoice.server.nlu;

import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.SemanticCandidate;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class RexHttpClient implements NluService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Semaphore capacity = new Semaphore(2);
    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient client;

    RexHttpClient(URI endpoint, long timeoutMs) {
        this.endpoint = endpoint;
        timeout = Duration.ofMillis(timeoutMs);
        client = HttpClient.newBuilder().connectTimeout(timeout).version(HttpClient.Version.HTTP_1_1).build();
    }

    @Override public CompletableFuture<Optional<NluHit>> recognize(String text) {
        var response = send(text);
        return propagateCancel(response.exceptionally(error -> Optional.empty()), response);
    }

    @Override public CompletableFuture<SemanticCandidate> candidate(String turnId, String text) {
        var response = send(text);
        return propagateCancel(NluCandidateMapper.adapt(turnId, text, response), response);
    }

    private CompletableFuture<Optional<NluHit>> send(String text) {
        if (text == null || text.isBlank() || text.length() > 96) return NONE.recognize(text);
        if (!capacity.tryAcquire()) return CompletableFuture.failedFuture(new IllegalStateException("busy"));
        CompletableFuture<HttpResponse<String>> exchange;
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(Map.of("text", text))))
                    .build();
            exchange = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            capacity.release();
            return CompletableFuture.failedFuture(e);
        }
        // JDK 21 request timeout stops at headers. Keep the exchange cancellable while
        // timing the full body, with one cleanup stage independent of caller cancellation.
        var completed = exchange.copy().orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((response, error) -> {
                    if (error instanceof TimeoutException) exchange.cancel(true);
                    capacity.release();
                });
        return propagateCancel(completed.thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("NLU unavailable");
            return NluCandidateMapper.decode(text, response.body());
        }), exchange);
    }

    private static <T> CompletableFuture<T> propagateCancel(CompletableFuture<T> result,
                                                          CompletableFuture<?> source) {
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) source.cancel(true);
        });
        return result;
    }
}
