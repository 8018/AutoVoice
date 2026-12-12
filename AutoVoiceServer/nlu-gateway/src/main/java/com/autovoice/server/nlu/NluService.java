package com.autovoice.server.nlu;

import com.autovoice.server.climate.ClimateIntent;
import com.autovoice.server.contracts.NluHit;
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

    static NluService rex(URI endpoint, long timeoutMs) {
        var timeout = Duration.ofMillis(timeoutMs);
        var client = HttpClient.newBuilder().connectTimeout(timeout).version(HttpClient.Version.HTTP_1_1).build();
        var json = new ObjectMapper();
        var capacity = new Semaphore(2);
        return text -> {
            if (text == null || text.isBlank() || text.length() > 96 || !capacity.tryAcquire())
                return NONE.recognize(text);
            try {
                var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("text", text))))
                        .build();
                return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .handle((response, error) -> {
                            capacity.release();
                            if (error == null && response.statusCode() == 200) {
                                try {
                                    return ClimateIntent.decode(response.body()).map(i -> new NluHit(text, i));
                                } catch (java.io.IOException ignored) { /* invalid response is a miss */ }
                            }
                            return Optional.<NluHit>empty();
                        });
            } catch (Exception e) {
                capacity.release();
                return NONE.recognize(text);
            }
        };
    }
}
