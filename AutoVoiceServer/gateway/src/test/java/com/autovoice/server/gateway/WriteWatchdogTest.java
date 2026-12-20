package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class WriteWatchdogTest {
    @Test
    void loneBlockedSendRetainsBudgetEvenWhenCloseBlocksAndReenters() throws Exception {
        var now = new AtomicLong();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var writer = new ConnectionWriter(1, 1 << 22, 12000, now::get, frame -> {
            entered.countDown();
            release.await();
        }, (source, cause) -> {
            closes.incrementAndGet();
            source.invalidate(ConnectionWriter.Cause.CLOSED);
            closing.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[128], () -> OutboundFrame.Claim.SEND, ignored -> {}));
            entered.await();
            now.set(MILLISECONDS.toNanos(9999));
            writer.checkDeadline();
            assertNull(writer.snapshot().cause());
            now.set(MILLISECONDS.toNanos(10000));
            writer.checkDeadline();
            closing.await();
            now.set(MILLISECONDS.toNanos(10001));
            writer.checkDeadline();
            assertEquals(ConnectionWriter.Cause.TIMEOUT, writer.snapshot().cause());
            assertEquals(128, writer.snapshot().bytes());
            assertTrue(writer.snapshot().writerAlive());
            assertTrue(writer.snapshot().inFlight());
        } finally {
            release.countDown();
        }
        writer.join();
        assertEquals(0, writer.snapshot().bytes());
        assertEquals(1, closes.get());
    }

    @Test
    void independentTimerWakesWithoutPollingOrFollowupSend() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var writer = new ConnectionWriter(1, 128, 500, System::nanoTime, frame -> {
            entered.countDown();
            release.await();
        }, (source, cause) -> closed.countDown());
        try {
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[1], () -> OutboundFrame.Claim.SEND, ignored -> {}));
            entered.await();
            assertTrue(closed.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(ConnectionWriter.Cause.TIMEOUT, writer.snapshot().cause());
            assertEquals(1, writer.snapshot().bytes());
        } finally {
            release.countDown();
            writer.invalidate(ConnectionWriter.Cause.CLOSED);
            writer.join();
        }
    }

    @Test
    void queueHeadExpiresWhilePriorReceiptIsBlocked() throws Exception {
        var now = new AtomicLong();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sends = new AtomicInteger();
        var writer = new ConnectionWriter(1, 128, 50, now::get, frame -> sends.incrementAndGet(),
                (source, cause) -> {});
        try {
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[1], () -> OutboundFrame.Claim.SEND, result -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            entered.await();
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[1], () -> OutboundFrame.Claim.SEND, ignored -> {}));
            now.set(MILLISECONDS.toNanos(49));
            assertEquals(MILLISECONDS.toNanos(1), writer.checkDeadline());
            now.set(MILLISECONDS.toNanos(50));
            writer.checkDeadline();
            assertEquals(ConnectionWriter.Cause.TIMEOUT, writer.snapshot().cause());
            assertEquals(0, writer.snapshot().bytes());
        } finally {
            release.countDown();
            writer.invalidate(ConnectionWriter.Cause.CLOSED);
            writer.join();
        }
        assertEquals(1, sends.get());
    }

    @Test
    void simultaneousTimeoutAndExplicitCloseHaveOneWinner() throws Exception {
        var now = new AtomicLong();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var writer = new ConnectionWriter(1, 128, 10_000, now::get, frame -> {
            entered.countDown();
            release.await();
        }, (source, cause) -> {
            closes.incrementAndGet();
            closed.countDown();
        });
        try {
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[128], () -> OutboundFrame.Claim.SEND, ignored -> {}));
            entered.await();
            now.set(MILLISECONDS.toNanos(10000));
            var timeout = Thread.startVirtualThread(writer::checkDeadline);
            writer.invalidate(ConnectionWriter.Cause.CLOSED);
            timeout.join();
            closed.await();
            assertEquals(128, writer.snapshot().bytes());
        } finally {
            release.countDown();
            writer.join();
        }
        assertEquals(1, closes.get());
        assertEquals(0, writer.snapshot().frames());
        assertEquals(0, writer.snapshot().bytes());
    }
}
