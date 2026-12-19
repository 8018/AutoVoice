package com.autovoice.server.arbitration;

/**
 * Minimal scheduling seam for {@link RaceArbiter}: every timer and every message-drain dispatch
 * goes through this interface. Production uses {@link ExecutorArbiterScheduler} around the shared
 * {@code ScheduledExecutorService}; tests can drive the same code with virtual time and no threads.
 */
public interface ArbiterScheduler {

    /** Current time in milliseconds, used to stamp decision log entries. */
    long nowMs();

    /**
     * Runs a message-drain task. The arbiter serializes message handling itself, so the scheduler
     * may run the task inline or on any worker thread.
     */
    void execute(Runnable task);

    /**
     * Schedules a one-shot task to run after {@code delayMs} milliseconds.
     *
     * @return a handle that cancels the task if it has not run yet; cancelling a finished task is a no-op
     */
    ScheduledHandle schedule(long delayMs, Runnable task);

    /** Cancellation handle for one scheduled task. */
    @FunctionalInterface
    interface ScheduledHandle {
        void cancel();
    }
}
