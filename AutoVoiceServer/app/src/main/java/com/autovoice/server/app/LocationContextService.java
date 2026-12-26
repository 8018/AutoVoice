package com.autovoice.server.app;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Separate capacity and an end-to-end deadline for optional position enrichment. */
final class LocationContextService implements LocationContextEnricher, AutoCloseable {
    interface Source { SessionContext enrichLocation(SessionContext context, long deadlineNanos, StageGate gate); }
    private final Source registry;
    private final long budgetMs;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "location-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private final java.util.Set<CompletableFuture<SessionContext>> pending = ConcurrentHashMap.newKeySet();

    LocationContextService(Source registry) { this(registry, 4, 16, 2500); }
    LocationContextService(Source registry, int threads, int queue, long budgetMs) {
        this.registry = registry;
        this.budgetMs = budgetMs;
        this.workers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queue), r -> {
                    Thread thread = new Thread(r, "location-enrichment");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override public CompletableFuture<SessionContext> enrich(SessionContext context, StageGate gate) {
        if (RequestLocation.from(context) == null) return CompletableFuture.completedFuture(context);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        var task = new AtomicReference<FutureTask<Void>>();
        var finished = new java.util.concurrent.atomic.AtomicBoolean();
        var result = new CompletableFuture<SessionContext>();
        pending.add(result);
        result.whenComplete((value, error) -> {
            pending.remove(result);
            FutureTask<Void> running = task.get();
            if (running != null) {
                running.cancel(!finished.get());
                workers.remove(running);
            }
        });
        FutureTask<Void> work = new FutureTask<>(() -> {
            if (result.isDone() || System.nanoTime() >= deadlineNanos) {
                result.complete(context);
                return null;
            }
            SessionContext enriched;
            try {
                gate.start();
                enriched = registry.enrichLocation(context, deadlineNanos, gate);
            } catch (RuntimeException unavailable) {
                var revoked = StageGate.Revoked.find(unavailable);
                if (revoked != null) {
                    finished.set(true);
                    result.completeExceptionally(revoked);
                    return null;
                }
                enriched = context;
            }
            finished.set(true);
            result.complete(enriched);
            return null;
        });
        task.set(work);
        try {
            ScheduledFuture<?> deadline = deadlines.schedule(() -> result.complete(context), budgetMs, TimeUnit.MILLISECONDS);
            result.whenComplete((value, error) -> deadline.cancel(false));
            workers.execute(work);
            if (result.isDone()) {
                work.cancel(true);
                workers.remove(work);
            }
        } catch (RejectedExecutionException unavailable) { result.complete(context); }
        return result;
    }

    @Override public void close() {
        pending.forEach(future -> future.cancel(true));
        deadlines.shutdownNow();
        workers.shutdownNow();
    }
}
