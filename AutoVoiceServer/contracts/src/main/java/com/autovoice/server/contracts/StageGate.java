package com.autovoice.server.contracts;

import com.autovoice.server.contracts.telemetry.TelemetryRecorder;

/** Per-operation admission. A successful acquisition starts exactly one stage.
 * The caller performs I/O outside the gate and reacquires after every queue or retry. */
@FunctionalInterface
public interface StageGate {
    StageGate OPEN = () -> true;

    boolean tryStart();

    /** Original gateway deadline, including queue time. This is not an admission. */
    default java.util.OptionalLong remainingNanos() { return java.util.OptionalLong.empty(); }

    /** Acquire exactly once immediately before each actual paid attempt, including retries. */
    default boolean tryPaidStart() { return tryStart(); }

    /** Preserve historical payloads on unmetered connections and in local evaluations. */
    default boolean isMetered() { return this != OPEN; }

    /** A refused reservation throws Revoked. Legacy gates retain their per-attempt checks. */
    default AttemptTicket reserve(AttemptTicket.Reservation quote) {
        if (!tryPaidStart()) throw new Revoked();
        return AttemptTicket.FREE;
    }

    /** Return an immutable request-scoped recording context. Never store caller identity globally. */
    default TelemetryRecorder scopeRecorder(TelemetryRecorder downstream) { return downstream; }

    /** Register cancellation until the caller closes the registration. */
    default AutoCloseable onCancel(Runnable cancel) { return () -> {}; }

    default void start() {
        if (!tryStart()) throw new Revoked();
    }

    /** Terminal even when an executor wraps it or a tool normally formats failures. */
    final class Revoked extends java.util.concurrent.CancellationException {
        public static void rethrow(Throwable error) {
            var revoked = find(error);
            if (revoked != null) throw revoked;
        }

        public static Revoked find(Throwable error) {
            if (error == null) return null;
            var seen = new java.util.IdentityHashMap<Throwable, Boolean>();
            for (Throwable cause = error; cause != null && seen.put(cause, true) == null; cause = cause.getCause()) {
                if (cause instanceof Revoked revoked) return revoked;
            }
            return null;
        }

        public Revoked() { super("operation no longer admits new stages"); }
    }
}
