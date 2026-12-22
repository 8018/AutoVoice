package com.autovoice.server.gateway;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Per handler. Never enter a writer, admission or provider lock while holding this monitor. */
final class GatewayDrain {
    private enum State { OPEN, WAITING, SAFE, FORCED }
    private State state = State.OPEN;
    private int producers, travelProducers, slots, receipts;
    private final EnumMap<OutboundFrame.Result, Long> results = new EnumMap<>(OutboundFrame.Result.class);

    synchronized void begin(java.util.concurrent.ScheduledExecutorService timer, long millis, Runnable force) {
        if (state != State.OPEN) return;
        state = State.WAITING;
        settle();
        if (state == State.WAITING) timer.schedule(() -> {
            synchronized (this) {
                if (state != State.WAITING) return;
                state = State.FORCED;
            }
            Thread.startVirtualThread(force);
        }, millis, TimeUnit.MILLISECONDS);
    }

    synchronized boolean draining() { return state != State.OPEN; }
    synchronized boolean safe() { return state == State.SAFE; }

    // During drain only continuations of existing work can still enter.
    synchronized boolean enter(boolean continuation) {
        if (state != State.OPEN && !(continuation && state == State.WAITING)) return false;
        producers++;
        return true;
    }

    // Register before the dispatching producer leaves, including already completed stages.
    void observe(java.util.concurrent.CompletionStage<?> delivery) {
        if (enter(true)) delivery.whenComplete((value, failure) -> leave());
    }

    // Count before dispatch. Cancellation of output alone does not stop a running guide.
    boolean trackTravel(Supplier<CompletionStage<Void>> dispatch) {
        synchronized (this) {
            if (!enter(true)) return false;
            travelProducers++;
        }
        try {
            dispatch.get().whenComplete((ignored, failure) -> travelFinished());
            return true;
        } catch (RuntimeException | Error failure) {
            travelFinished();
            throw failure;
        }
    }

    private synchronized void travelFinished() {
        travelProducers--;
        leave();
    }

    void execute(java.util.concurrent.Executor executor, Runnable action) {
        if (!enter(true)) return;
        try {
            executor.execute(() -> {
                try { action.run(); }
                finally { leave(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            leave();
            throw rejected;
        }
    }

    void runPending(Runnable action) {
        if (!enter(true)) return;
        try { action.run(); }
        finally { leave(); }
    }

    synchronized void leave() {
        producers--;
        settle();
    }

    synchronized void allocated() { slots++; }
    synchronized void released() {
        slots--;
        settle();
    }

    synchronized boolean reserve() {
        if (state == State.SAFE || state == State.FORCED) return false;
        receipts++;
        return true;
    }

    synchronized void received(OutboundFrame.Result result) {
        results.merge(result, 1L, Long::sum);
        receipts--;
        settle();
    }

    private void settle() {
        if (state == State.WAITING && producers == 0 && slots == 0 && receipts == 0) state = State.SAFE;
    }

    synchronized Map<String, Object> snapshot() {
        return Map.of("state", state.name(), "producers", producers, "slots", slots,
                "travelProducers", travelProducers, "pendingReceipts", receipts, "receipts", Map.copyOf(results));
    }
}
