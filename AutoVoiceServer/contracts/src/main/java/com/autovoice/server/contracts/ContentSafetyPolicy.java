package com.autovoice.server.contracts;

/** Internal admission control. A rejection is terminal, never a retryable tool error. */
@FunctionalInterface
public interface ContentSafetyPolicy {
    void check(String stage, String text);

    final class Blocked extends RuntimeException {
        public Blocked() { super("content policy denied"); }

        public static boolean causedBy(Throwable error) {
            for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
                if (error instanceof Blocked) return true;
            }
            return false;
        }
    }
}
