package com.autovoice.server.gateway;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A turn-scoped output capability owned by the session layer.
 *
 * <p>Revocation suppresses every user-visible output for this turn and wakes the connection
 * worker so a newer admitted turn can proceed. It deliberately does not cancel ASR, NLU, LLM,
 * tool, or arbitration futures: those producers may finish naturally and remain observable in
 * telemetry, while their output sinks keep consulting this immutable turn handle.</p>
 */
final class TurnOutputPermit {

    enum RevocationReason { CANCELLED, SUPERSEDED, CONNECTION_CLOSED }

    private final String utteranceId;
    private final String segmentId;
    private final AtomicReference<RevocationReason> reason = new AtomicReference<>();
    private final CompletableFuture<RevocationReason> revoked = new CompletableFuture<>();

    TurnOutputPermit(String utteranceId, String segmentId) {
        this.utteranceId = utteranceId;
        this.segmentId = segmentId;
    }

    String utteranceId() {
        return utteranceId;
    }

    String segmentId() {
        return segmentId;
    }

    boolean allowsOutput() {
        return reason.get() == null;
    }

    boolean revoke(RevocationReason revocationReason) {
        synchronized (this) {
            if (!markRevoked(revocationReason)) return false;
        }
        wake();
        return true;
    }

    /** May be called under the admission monitor. Never complete a future here. */
    boolean markRevoked(RevocationReason value) {
        synchronized (reason) {
            return reason.compareAndSet(null, java.util.Objects.requireNonNull(value));
        }
    }

    boolean tryStart(TurnDeadline deadline) {
        synchronized (reason) {
            return allowsOutput() && (deadline == null || deadline.remainingNanos() > 0);
        }
    }

    // Separate from admit(): revocation must never wait for transport or provider I/O.
    boolean commitLocal(Runnable change) {
        synchronized (reason) {
            if (!allowsOutput()) return false;
            change.run();
            return true;
        }
    }

    void wake() {
        revoked.complete(java.util.Objects.requireNonNull(reason()));
    }

    /**
     * Admission commits at the reason read. A subsequent mark cannot recall admitted work.
     * Legacy revoke still serializes with the callback. Never wait for it under the turn lock.
     */
    synchronized boolean admit(Runnable output) {
        if (!allowsOutput()) return false;
        output.run();
        return true;
    }

    CompletableFuture<RevocationReason> revoked() {
        return revoked;
    }

    RevocationReason reason() {
        return reason.get();
    }
}
