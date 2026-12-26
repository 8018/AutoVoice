package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.AttemptTicket;

import com.autovoice.server.contracts.StageGate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** One independent request, bound to the original socket and authorization generation. */
final class GatewayOperation implements TtsProvider.Meter, AutoCloseable {
    private final GatewayConnection owner;
    private final Object key;
    private final VoiceLease lease;
    private List<Runnable> pending = new ArrayList<>();

    GatewayOperation(GatewayConnection owner, Object key, VoiceLease lease) {
        this.owner = owner;
        this.key = key;
        this.lease = lease;
    }

    @Override public synchronized boolean tryStart() {
        return pending != null && !owner.closed && owner.lease == lease;
    }

    @Override public boolean tryPaidStart() {
        try {
            reserve(new CostLedger.Quote(CostLedger.Service.OTHER, 100_000_000L, 1));
            return true;
        } catch (StageGate.Revoked denied) {
            return false;
        }
    }

    @Override public boolean isMetered() { return lease != null || owner.invited; }

    @Override public Runnable reserveSpeech(String text) {
        var amount = ProviderPricing.speech(text);
        var ticket = ProviderPricing.reserveSpeech(this, amount);
        return () -> ticket.settle(amount);
    }

    @Override public AttemptTicket reserve(AttemptTicket.Reservation quote) {
        start();
        var ticket = owner.reserve(quote);
        start();
        return ticket;
    }

    @Override public AutoCloseable onCancel(Runnable action) {
        synchronized (this) {
            if (tryStart()) {
                pending.add(action);
                return () -> unregister(action);
            }
        }
        action.run();
        return () -> {};
    }

    private synchronized void unregister(Runnable action) {
        if (pending != null) pending.remove(action);
    }

    /** Keep the original future cancellable when our independent waiting deadline expires. */
    <T> void navigate(GatewayDrain drain, Supplier<CompletableFuture<T>> launch, BiConsumer<T, Throwable> deliver) {
        CompletableFuture<T> result;
        try {
            start();
            result = java.util.Objects.requireNonNull(launch.get());
        } catch (RuntimeException failure) {
            result = CompletableFuture.failedFuture(failure);
        }
        var task = result;
        onCancel(() -> task.cancel(true));
        drain.observe(task.copy().orTimeout(7, TimeUnit.SECONDS).whenComplete((value, error) -> {
            close();
            deliver.accept(value, error);
        }));
    }

    @Override public void close() {
        List<Runnable> actions;
        synchronized (this) {
            if (pending == null) return;
            actions = pending;
            pending = null;
        }
        owner.independent.remove(key, this);
        for (var action : actions) {
            try { action.run(); }
            catch (RuntimeException ignored) { /* Continue cancelling independent resources. */ }
        }
    }
}
