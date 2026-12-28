package com.autovoice.server.agentloop;

import java.util.OptionalLong;

/** Request-local quotas. Tool workers consume batch slots after dequeue, independently of paid admission. */
public final class ContinuationBudget {
    private int attempts, reserved;
    private boolean corrected, retried;

    public static boolean canContinue(long executionLeftNs, OptionalLong gatewayLeftNs, long reserveNs) {
        return reserveNs >= 0 && Math.min(executionLeftNs, gatewayLeftNs.orElse(0)) > reserveNs;
    }

    public synchronized boolean tryBatch(int size) {
        if (size < 1 || size > 2 || reserved != 0 || attempts + size > 4) return false;
        reserved = size;
        return true;
    }

    public synchronized boolean dispatch() {
        if (reserved == 0) return false;
        reserved--;
        attempts++;
        return true;
    }

    public synchronized boolean hasCapacity() { return attempts < 4; }
    public synchronized void releaseUnused() { reserved = 0; }
    public boolean tryCorrection() {
        if (corrected) return false;
        corrected = true;
        return true;
    }
    public boolean tryRetry() {
        if (retried) return false;
        retried = true;
        return true;
    }
}
