package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.testing.TestClock;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduces the handoff between a released drain and a new drain deterministically on one thread
 * with virtual time: no threads, latches or sleeps.
 */
class RaceArbiterDrainTest {
    @Test
    void releasedConsumerCannotClearTheNewConsumerOwnership() throws Exception {
        var scheduler = new VirtualClockArbiterScheduler(new TestClock(0));
        scheduler.setAutoRunReady(false);
        var arbiter = new RaceArbiter(60_000, scheduler, entry -> {});

        Field flagField = RaceArbiter.class.getDeclaredField("draining");
        flagField.setAccessible(true);
        AtomicBoolean draining = (AtomicBoolean) flagField.get(arbiter);

        Method drainMethod = RaceArbiter.class.getDeclaredMethod("drainMessages");
        drainMethod.setAccessible(true);
        Runnable drain = () -> {
            try { drainMethod.invoke(arbiter); }
            catch (Exception failure) { throw new AssertionError(failure); }
        };

        AtomicBoolean handoffTriggered = new AtomicBoolean();
        AtomicBoolean secondConsumerVerified = new AtomicBoolean();
        AtomicBoolean thirdRan = new AtomicBoolean();
        ArrayBlockingQueue<Runnable> messages = new ArrayBlockingQueue<>(1024) {
            @Override public boolean isEmpty() {
                if (handoffTriggered.compareAndSet(false, true)) {
                    // The first drain has just released ownership. A producer posts, claims the flag
                    // and schedules a new drain before the released consumer checks the flag again.
                    offer(() -> {
                        assertTrue(draining.get(), "the second consumer must own the drain");
                        assertFalse(draining.compareAndSet(false, true), "a third consumer must not start");
                        assertTrue(offer(() -> thirdRan.set(true)), "a message posted while draining stays queued");
                        secondConsumerVerified.set(true);
                    });
                    assertTrue(draining.compareAndSet(false, true), "the producer's new drain claims ownership");
                    scheduler.execute(drain);
                }
                return super.isEmpty();
            }
        };
        Field queueField = RaceArbiter.class.getDeclaredField("messages");
        queueField.setAccessible(true);
        queueField.set(arbiter, messages);

        draining.set(true);
        drain.run(); // the "first drain" is released while another consumer is already queued

        assertTrue(handoffTriggered.get());
        assertTrue(draining.get(), "the released consumer must not clear the new consumer's ownership");
        assertFalse(secondConsumerVerified.get(), "the new drain is scheduled but has not started yet");

        scheduler.runReady();
        assertTrue(secondConsumerVerified.get(), "the second consumer runs its message and still owns the drain");
        assertTrue(thirdRan.get(), "the message posted during the second drain is drained by that same consumer");
        assertFalse(draining.get(), "ownership is released once the queue is empty");
        assertEquals(0, scheduler.pendingTimers());
        assertTrue(messages.isEmpty());
        for (int i = 0; i < 8; i++) {
            AtomicBoolean once = new AtomicBoolean();
            assertTrue(messages.offer(() -> assertTrue(once.compareAndSet(false, true))));
            assertTrue(draining.compareAndSet(false, true));
            scheduler.execute(drain);
            scheduler.runReady();
            assertTrue(once.get());
            assertTrue(messages.isEmpty());
            assertFalse(draining.get());
            assertEquals(0, scheduler.pendingTimers());
        }
    }
}
