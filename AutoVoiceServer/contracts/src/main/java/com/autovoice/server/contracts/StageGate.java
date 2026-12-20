package com.autovoice.server.contracts;

/** Per-operation admission. A successful acquisition starts exactly one stage.
 * The caller performs I/O outside the gate and reacquires after every queue or retry. */
@FunctionalInterface
public interface StageGate {
    StageGate OPEN = () -> true;

    boolean tryStart();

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
