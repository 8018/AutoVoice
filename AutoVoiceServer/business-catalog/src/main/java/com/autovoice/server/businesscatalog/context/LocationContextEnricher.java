package com.autovoice.server.businesscatalog.context;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Async, bounded trusted enrichment shared by text, batch speech and streaming speech routing. */
@FunctionalInterface
public interface LocationContextEnricher {
    LocationContextEnricher NONE = (context, gate) -> CompletableFuture.completedFuture(context);
    CompletableFuture<SessionContext> enrich(SessionContext context, StageGate gate);

    default <T> CompletableFuture<T> then(SessionContext context, StageGate gate,
            Function<SessionContext, CompletableFuture<T>> next) {
        AtomicReference<CompletableFuture<?>> stage = new AtomicReference<>();
        CompletableFuture<T> result = new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt) {
                boolean cancelled = super.cancel(interrupt);
                var active = stage.get();
                if (active != null) active.cancel(interrupt);
                return cancelled;
            }
        };
        CompletableFuture<SessionContext> enrichment;
        try { enrichment = enrich(context, gate); }
        catch (RuntimeException error) { enrichment = CompletableFuture.failedFuture(error); }
        stage.set(enrichment);
        enrichment.whenComplete((enriched, error) -> {
            if (result.isDone()) return;
            try {
                StageGate.Revoked.rethrow(error);
                gate.start();
                var downstream = next.apply(error == null && enriched != null ? enriched : context);
                stage.set(downstream);
                if (result.isCancelled()) downstream.cancel(true);
                downstream.whenComplete((value, failure) -> {
                    if (failure == null) result.complete(value);
                    else result.completeExceptionally(failure);
                });
            } catch (Throwable failure) { result.completeExceptionally(failure); }
        });
        return result;
    }
}
