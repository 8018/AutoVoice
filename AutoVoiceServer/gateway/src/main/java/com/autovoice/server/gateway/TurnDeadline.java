package com.autovoice.server.gateway;

import com.autovoice.server.arbitration.ArbiterScheduler;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One monotonic budget, including time in the admission slot and executor queue. */
record TurnDeadline(long expiresAt, LongSupplier clock) {
    static TurnDeadline start(long safetyMs, boolean text, LongSupplier clock) {
        long limit = text ? Math.min(45_000, safetyMs) : safetyMs;
        return new TurnDeadline(clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, limit)), clock);
    }

    /** RaceArbiter starts after synchronous preparation. Cap its timers at the same instant. */
    ArbiterScheduler bound(ScheduledExecutorService executor) {
        return new ArbiterScheduler() {
            public long nowMs() { return System.currentTimeMillis(); }
            public void execute(Runnable task) { Thread.startVirtualThread(task); }
            public ScheduledHandle schedule(long delayMs, Runnable task) {
                long delay = Math.min(TimeUnit.MILLISECONDS.toNanos(delayMs), remainingNanos());
                var future = executor.schedule(() -> Thread.startVirtualThread(task), delay, TimeUnit.NANOSECONDS);
                return () -> future.cancel(false);
            }
        };
    }

    long remainingNanos() {
        return Math.max(0, expiresAt - clock.getAsLong());
    }
}
