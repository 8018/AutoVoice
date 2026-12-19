package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.testing.TestClock;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Covers the scheduling seam itself: production wrapper delegation and virtual test time. */
class ArbiterSchedulerTest {

    @Test
    void executorArbiterSchedulerDelegatesExecuteAndScheduleInMilliseconds() {
        AtomicReference<Runnable> executed = new AtomicReference<>();
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        AtomicReference<Long> scheduledDelay = new AtomicReference<>();
        AtomicReference<TimeUnit> scheduledUnit = new AtomicReference<>();
        AtomicBoolean cancelCalled = new AtomicBoolean();
        AtomicBoolean cancelInterrupted = new AtomicBoolean(true);

        ScheduledFuture<?> future = (ScheduledFuture<?>) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ScheduledFuture.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "cancel" -> {
                            cancelCalled.set(true);
                            cancelInterrupted.set((Boolean) args[0]);
                            yield true;
                        }
                        case "toString" -> "scheduled-future";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
        ScheduledExecutorService executor = (ScheduledExecutorService) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{ScheduledExecutorService.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "schedule" -> {
                            scheduled.set((Runnable) args[0]);
                            scheduledDelay.set((Long) args[1]);
                            scheduledUnit.set((TimeUnit) args[2]);
                            yield future;
                        }
                        case "execute" -> {
                            executed.set((Runnable) args[0]);
                            yield null;
                        }
                        case "toString" -> "recording-executor";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });

        long before = System.currentTimeMillis();
        ExecutorArbiterScheduler scheduler = new ExecutorArbiterScheduler(executor);
        long now = scheduler.nowMs();
        long after = System.currentTimeMillis();
        assertTrue(now >= before && now <= after);

        Runnable task = () -> { };
        scheduler.execute(task);
        assertSame(task, executed.get());

        ArbiterScheduler.ScheduledHandle handle = scheduler.schedule(60_000, task);
        assertSame(task, scheduled.get());
        assertEquals(60_000L, scheduledDelay.get().longValue());
        assertEquals(TimeUnit.MILLISECONDS, scheduledUnit.get());

        handle.cancel();
        assertTrue(cancelCalled.get());
        assertFalse(cancelInterrupted.get(), "cancel(false): a running task must never be interrupted");
    }

    @Test
    void virtualSchedulerRunsDueTimersInSchedulingOrderAndCancelsBeforeDue() {
        TestClock clock = new TestClock(10);
        VirtualClockArbiterScheduler scheduler = new VirtualClockArbiterScheduler(clock);
        List<String> ran = new ArrayList<>();
        scheduler.schedule(5, () -> ran.add("a@" + clock.now()));
        ArbiterScheduler.ScheduledHandle cancelled = scheduler.schedule(5, () -> ran.add("cancelled"));
        scheduler.schedule(5, () -> ran.add("b@" + clock.now()));
        cancelled.cancel();

        scheduler.advance(4);
        assertEquals(List.of(), ran);
        scheduler.advance(1);
        assertEquals(List.of("a@15", "b@15"), ran);
        assertEquals(15, clock.now());
        assertEquals(0, scheduler.pendingTimers());
    }
}
