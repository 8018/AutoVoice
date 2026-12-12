package com.autovoice.server.contracts;

import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class LocationContextEnricherTest {
    private final SessionContext context = new SessionContext("s", "zh", Map.of());
    @Test void cancellationDuringEnrichmentPreventsPlanning() {
        var pending = new CompletableFuture<SessionContext>();
        LocationContextEnricher enricher = ignored -> pending;
        var calls = new AtomicInteger();
        var result = enricher.then(context, ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("unexpected");
        });
        assertTrue(result.cancel(true));
        pending.complete(context);
        assertEquals(0, calls.get());
        assertTrue(pending.isCancelled());
    }
    @Test void cancellationAfterEnrichmentCancelsActiveModel() {
        var model = new CompletableFuture<String>();
        var result = LocationContextEnricher.NONE.then(context, ignored -> model);
        result.cancel(true);
        assertTrue(model.isCancelled());
    }
    @Test void enrichmentFailureKeepsOnlyThisRequestsOriginalContext() {
        LocationContextEnricher enricher = ignored -> CompletableFuture.failedFuture(new IllegalStateException("unavailable"));
        assertSame(context, enricher.then(context, CompletableFuture::completedFuture).join());
    }
}
