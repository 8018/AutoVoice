package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.testing.TestClock;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Deterministic, single-threaded {@link ArbiterScheduler} for tests.
 *
 * <p>Time comes only from the shared {@link TestClock}; tasks never run on a real thread.
 * {@link #advance(long)} moves virtual time to each due timer in (dueMs, scheduling order) order,
 * runs it at exactly its due time, and drains every runnable passed to {@link #execute} before
 * time moves on. A timer queued first therefore wins a same-millisecond tie.</p>
 */
final class VirtualClockArbiterScheduler implements ArbiterScheduler {
    private final TestClock clock;
    private final PriorityQueue<Timer> timers = new PriorityQueue<>(
            Comparator.comparingLong((Timer timer) -> timer.dueMs).thenComparingLong(timer -> timer.sequence));
    private final ArrayDeque<Runnable> ready = new ArrayDeque<>();
    private boolean autoRunReady = true;
    private boolean runningReady;
    private long nextSequence;

    VirtualClockArbiterScheduler(TestClock clock) {
        this.clock = clock;
    }

    VirtualClockArbiterScheduler(long startMs) {
        this(new TestClock(startMs));
    }

    TestClock clock() {
        return clock;
    }

    long now() {
        return clock.now();
    }

    /**
     * When false, {@link #execute} only queues its runnable until {@link #runReady()} is called.
     * Used to hold the serial drain still while filling the arbiter message queue.
     */
    void setAutoRunReady(boolean autoRunReady) {
        this.autoRunReady = autoRunReady;
    }

    @Override
    public long nowMs() {
        return clock.now();
    }

    @Override
    public ScheduledHandle schedule(long delayMs, Runnable task) {
        if (delayMs < 0) throw new IllegalArgumentException("delayMs must be >= 0");
        Timer timer = new Timer(clock.now() + delayMs, nextSequence++, task);
        timers.add(timer);
        return () -> {
            timer.cancelled = true;
            timers.remove(timer);
        };
    }

    @Override
    public void execute(Runnable task) {
        ready.add(task);
        if (autoRunReady) runReady();
    }

    /** Runs queued drain tasks in FIFO order; tasks queued re-entrantly are picked up as well. */
    void runReady() {
        if (runningReady) return;
        runningReady = true;
        try {
            Runnable task;
            while ((task = ready.poll()) != null) task.run();
        } finally {
            runningReady = false;
        }
    }

    /** Advances virtual time by {@code ms} milliseconds, firing every timer that becomes due. */
    void advance(long ms) {
        if (ms < 0) throw new IllegalArgumentException("ms must be >= 0");
        advanceTo(clock.now() + ms);
    }

    /** Advances virtual time to {@code targetMs}, firing due timers at their exact due time. */
    void advanceTo(long targetMs) {
        if (targetMs < clock.now()) throw new IllegalArgumentException("cannot move virtual time backwards");
        while (true) {
            Timer next = timers.peek();
            if (next == null || next.dueMs > targetMs) break;
            timers.poll();
            if (next.cancelled) continue;
            clock.set(next.dueMs);
            next.task.run();
            if (autoRunReady) runReady();
        }
        clock.set(targetMs);
        if (autoRunReady) runReady();
    }

    /** Number of live timers still scheduled; cancelling removes a timer immediately. */
    int pendingTimers() {
        return timers.size();
    }

    private static final class Timer {
        final long dueMs;
        final long sequence;
        final Runnable task;
        boolean cancelled;

        Timer(long dueMs, long sequence, Runnable task) {
            this.dueMs = dueMs;
            this.sequence = sequence;
            this.task = task;
        }
    }
}
