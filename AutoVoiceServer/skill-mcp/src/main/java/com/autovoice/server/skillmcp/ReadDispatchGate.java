package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.StageGate;
import java.util.function.BooleanSupplier;

/** Recheck the pinned grant at the replay or paid MCP admission point. */
record ReadDispatchGate(StageGate delegate, BooleanSupplier authorized) implements StageGate {
    private void check() {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        if (delegate.remainingNanos().orElse(Long.MAX_VALUE) <= 0) throw new StageGate.Revoked();
        if (!authorized.getAsBoolean()) throw ReadAccess.denied();
    }
    @Override public boolean tryStart() {
        check();
        boolean ok = delegate.tryStart();
        if (ok) check();
        return ok;
    }
    @Override public AttemptTicket reserve(AttemptTicket.Reservation quote) {
        check();
        var ticket = delegate.reserve(quote);
        check();
        return ticket;
    }
    @Override public java.util.OptionalLong remainingNanos() { return delegate.remainingNanos(); }
    @Override public boolean isMetered() { return delegate.isMetered(); }
    @Override public AutoCloseable onCancel(Runnable cancel) { return delegate.onCancel(cancel); }
}
