package com.autovoice.server.gateway;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static com.autovoice.server.gateway.ConnectionWriter.Admission.*;
import static com.autovoice.server.gateway.ConnectionWriter.Cause;
import static com.autovoice.server.gateway.OutboundFrame.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class TerminalReplacementTest {
    private final AtomicLong now = new AtomicLong();
    private final CountDownLatch handoff = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CountDownLatch sending = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final BlockingQueue<Result> results = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> wire = new LinkedBlockingQueue<>();
    private final BlockingQueue<Cause> closed = new LinkedBlockingQueue<>();
    private final ConnectionWriter writer = new ConnectionWriter(1, 8, 10000, now::get, frame -> {
        wire.add(frame.text());
        sending.countDown();
        release.await();
    }, (w, cause) -> closed.add(cause));

    @AfterEach void stop() throws Exception {
        writer.invalidate(Cause.CLOSED);
        resume.countDown();
        release.countDown();
        writer.join();
        assertEquals(0, writer.snapshot().bytes());
        assertEquals(0, writer.snapshot().frames());
    }

    private OutboundFrame frame(Kind kind, String text, Consumer<Result> receipt) {
        return new OutboundFrame(1, kind, this, 0, text, null,
                () -> kind == Kind.REPLY ? Claim.REPLACE_WITH_TERMINAL : Claim.SEND, receipt);
    }

    private final CompletableFuture<ConnectionWriter.Admission> replacement = new CompletableFuture<>();

    private void revoke(String control) throws Exception {
        writer.tryEnqueue(frame(Kind.REPLY, "r", result -> {
            handoff.countDown();
            try { resume.await(); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            replacement.complete(writer.replaceTerminal(frame(Kind.CONTROL, control, results::add)));
        }));
        assertTrue(handoff.await(2, SECONDS));
    }

    @Test void oldestBudgetIncludesHandoffAndBlockedSend() throws Exception {
        revoke("control");
        writer.tryEnqueue(frame(Kind.ACK, "a", results::add));
        now.set(SECONDS.toNanos(9));
        resume.countDown();
        assertTrue(sending.await(2, SECONDS));
        assertEquals(8, writer.snapshot().bytes());
        assertEquals(2, writer.snapshot().frames());
        assertEquals(SECONDS.toNanos(1), writer.checkDeadline());
        now.set(SECONDS.toNanos(10));
        assertEquals(0, writer.checkDeadline());
        assertEquals(Cause.TIMEOUT, closed.poll(2, SECONDS));
        writer.invalidate(Cause.CLOSED);
        assertEquals(7, writer.snapshot().bytes());
        assertEquals(Result.CLOSED, results.poll(2, SECONDS));
        release.countDown();
        writer.join();
        assertEquals(Result.FAILED, results.poll());
        assertEquals(List.of("control"), List.copyOf(wire));
    }

    @Test void closeDuringHandoffCannotResurrectFrame() throws Exception {
        revoke("control");
        assertEquals(1, writer.snapshot().frames());
        assertEquals(1, writer.snapshot().bytes());
        writer.invalidate(Cause.CLOSED);
        resume.countDown();
        assertEquals(CLOSED, replacement.get(2, SECONDS));
        writer.join();
        assertTrue(wire.isEmpty());
    }

    @Test void largerControlCannotEvictAckToFit() throws Exception {
        revoke("control");
        writer.tryEnqueue(frame(Kind.ACK, "aa", results::add));
        resume.countDown();
        assertEquals(FULL, replacement.get(2, SECONDS));
        assertEquals(Cause.FULL, closed.poll(2, SECONDS));
        assertEquals(Result.CLOSED, results.poll(2, SECONDS));
        assertTrue(wire.isEmpty());
    }

    @Test void replacementKeepsPositionAndSettlesOnlyAfterLastReceipt() throws Exception {
        revoke("ctrl");
        assertFalse(writer.settled());
        var ack = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try {
            writer.tryEnqueue(frame(Kind.ACK, "ack", r -> {
                ack.countDown();
                try { finish.await(4, SECONDS); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
                results.add(r);
            }));
            resume.countDown();
            release.countDown();
            assertTrue(ack.await(2, SECONDS));
            assertEquals(List.of("ctrl", "ack"), List.copyOf(wire));
            assertEquals(0, writer.snapshot().frames());
            assertFalse(writer.awaitSettled(0, SECONDS));
        } finally {
            finish.countDown();
        }
        assertTrue(writer.awaitSettled(2, SECONDS));
        assertEquals(List.of(Result.WRITTEN, Result.WRITTEN), List.copyOf(results));
    }
}
