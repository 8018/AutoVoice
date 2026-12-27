package com.autovoice.server.gateway;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.autovoice.server.gateway.ConnectionWriter.Admission.*;
import static com.autovoice.server.gateway.ConnectionWriter.Cause;
import static com.autovoice.server.gateway.OutboundFrame.*;
import static com.autovoice.server.gateway.OutboundFrame.Claim.*;
import static com.autovoice.server.gateway.OutboundFrame.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ConnectionWriterTest {
    private static final int LIMIT = 4 << 20;
    private final List<ConnectionWriter> writers = new ArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();

    private ConnectionWriter writer(ConnectionWriter.Transport transport) {
        var writer = new ConnectionWriter(1, Integer.MAX_VALUE, 10000, System::nanoTime,
                transport, (source, cause) -> {});
        writers.add(writer);
        return writer;
    }

    private OutboundFrame text(Kind kind, Object turn, long revision, String data) {
        return new OutboundFrame(1, kind, turn, revision, data, null, () -> SEND, results::add);
    }

    private OutboundFrame chunk(int size) {
        return OutboundFrame.binary(1, new byte[size], () -> SEND, results::add);
    }

    @AfterEach
    void cleanup() throws Exception {
        release.countDown();
        for (var writer : writers) {
            writer.invalidate(Cause.CLOSED);
            writer.join();
            assertEquals(0, writer.snapshot().frames());
            assertEquals(0, writer.snapshot().bytes());
        }
    }

    @Test void boundedSpeechFlushSurvivesBlockedTransport() throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        var done = new CountDownLatch(1);
        var writer = writer(frame -> {
            release.await();
            if (frame.kind() == BINARY) output.writeBytes(frame.binary());
            else done.countDown();
        });
        var speech = new com.autovoice.server.businesscatalog.PendingSpeech();
        var expected = new java.io.ByteArrayOutputStream();
        var pcm = new byte[960];
        for (int part = 0; part < 300; part++) {
            java.util.Arrays.fill(pcm, (byte) part);
            expected.writeBytes(pcm);
            speech.chunk(pcm);
        }
        speech.deliver(new com.autovoice.server.businesscatalog.speech.OnlineAudioSink() {
            public void onChunk(byte[] bytes) {
                assertTrue(bytes.length <= 24_000);
                assertEquals(ACCEPTED, writer.tryEnqueue(OutboundFrame.binary(1, bytes, () -> SEND, results::add)));
            }
            public void onComplete(String value, com.autovoice.server.contracts.Intent action, String transcript) {
                assertEquals(ACCEPTED, writer.tryEnqueue(text(STREAM_END, null, 0, value)));
            }
        }, "晴天", null, "");
        assertEquals(13, writer.snapshot().frames());
        assertNull(writer.snapshot().cause());
        release.countDown();
        assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS));
        assertArrayEquals(expected.toByteArray(), output.toByteArray());
    }

    @Test
    void twoBlockedConnectionsLeaveHealthyWriterFree() throws Exception {
        var entered = new CountDownLatch(2);
        var done = new CountDownLatch(1);
        var threads = new ConcurrentLinkedQueue<Thread>();
        for (int i = 0; i < 2; i++) {
            writer(frame -> {
                threads.add(Thread.currentThread());
                entered.countDown();
                release.await();
            }).tryEnqueue(text(PENDING, new Object(), 1, "p"));
        }
        entered.await();
        var healthy = writer(frame -> {
            threads.add(Thread.currentThread());
            done.countDown();
        });
        try (var arbiter = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("gateway-arbiter").factory())) {
            assertEquals(ACCEPTED, arbiter.submit(() -> healthy.tryEnqueue(text(REPLY, null, 0, "ok"))).get());
        }
        done.await();
        assertEquals(3, threads.stream().distinct().count());
        assertTrue(threads.stream().allMatch(Thread::isVirtual));
    }

    @Test
    void utf8Base64AndBinaryBoundaries() {
        String chinese = "中".repeat((LIMIT - 1) / 3);
        String base64 = java.util.Base64.getEncoder().encodeToString(new byte[LIMIT / 4 * 3]);
        for (int delta = -1; delta <= 1; delta++) {
            int size = LIMIT + delta;
            for (var frame : List.of(chunk(size), text(REPLY, null, 0, chinese + "x".repeat(delta + 1)),
                    text(REPLY, null, 0, (base64 + "A").substring(0, size)))) {
                var writer = writer(f -> release.await());
                assertEquals(size, frame.encodedBytes());
                assertEquals(delta > 0 ? FULL : ACCEPTED, writer.tryEnqueue(frame));
                assertEquals(delta > 0 ? 0 : size, writer.snapshot().bytes());
                if (delta > 0) assertEquals(Cause.FULL, writer.snapshot().cause());
            }
        }
    }

    @Test
    void frameLimitCountsBlockedWriteAndClosesWithoutWaiting() throws Exception {
        var entered = new CountDownLatch(1);
        var writer = writer(f -> {
            entered.countDown();
            release.await();
        });
        writer.tryEnqueue(chunk(128));
        entered.await();
        for (int i = 2; i <= 256; i++) {
            assertEquals(ACCEPTED, writer.tryEnqueue(chunk(1)));
            assertEquals(i, writer.snapshot().frames());
        }
        assertEquals(FULL, writer.tryEnqueue(text(PENDING, this, 1, "p")));
        assertNull(writer.snapshot().cause());
        assertEquals(FULL, writer.tryEnqueue(chunk(1)));
        assertEquals(CLOSED, writer.tryEnqueue(chunk(1)));
        assertEquals(128, writer.snapshot().bytes());
        assertEquals(1, writer.snapshot().frames());
        assertEquals(Cause.FULL, writer.snapshot().cause());
    }

    @Test
    void byteLimitCountsInFlightAndRejectsCrossEpoch() throws Exception {
        var entered = new CountDownLatch(1);
        var writer = writer(f -> {
            entered.countDown();
            release.await();
        });
        assertEquals(STALE, writer.tryEnqueue(OutboundFrame.binary(2, new byte[1], () -> SEND, results::add)));
        writer.tryEnqueue(chunk(LIMIT - 3));
        entered.await();
        assertEquals(ACCEPTED, writer.tryEnqueue(text(REPLY, null, 0, "中")));
        assertEquals(LIMIT, writer.snapshot().bytes());
        assertEquals(FULL, writer.tryEnqueue(chunk(1)));
        assertEquals(LIMIT - 3, writer.snapshot().bytes());
    }

    @Test
    void coalescingRequiresExactIdentityKindAndNewerRevision() throws Exception {
        var entered = new CountDownLatch(1);
        var sent = new ArrayList<String>();
        var done = new CountDownLatch(4);
        var writer = writer(f -> {
            entered.countDown();
            release.await();
            sent.add(f.text());
            done.countDown();
        });
        var turn = new String("u1");
        writer.tryEnqueue(text(CHAT, null, 0, "chat"));
        entered.await();
        writer.tryEnqueue(text(PENDING, turn, 1, "old"));
        writer.tryEnqueue(text(PENDING, new String("u1"), 1, "other"));
        writer.tryEnqueue(text(PARTIAL, turn, 1, "partial"));
        assertEquals(COALESCED, writer.tryEnqueue(text(PENDING, turn, 3, "new")));
        assertEquals(STALE, writer.tryEnqueue(text(PENDING, turn, 2, "late")));
        assertEquals(19, writer.snapshot().bytes());
        assertEquals(Result.COALESCED, results.peek());
        release.countDown();
        done.await();
        assertEquals(List.of("chat", "other", "partial", "new"), sent);
    }

    @Test
    void concurrentProducersPreserveEachSequenceAndSinglePhysicalWrite() throws Exception {
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var done = new CountDownLatch(160);
        var sent = new ConcurrentLinkedQueue<String>();
        var writer = writer(f -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            release.await();
            sent.add(f.text());
            active.decrementAndGet();
            done.countDown();
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) {
                String prefix = i + "/";
                tasks.add(pool.submit(() -> {
                    for (int j = 0; j < 20; j++) {
                        assertEquals(ACCEPTED, writer.tryEnqueue(text(j % 2 == 0 ? CHAT : ACK, null, 0, prefix + j)));
                    }
                }));
            }
            for (var task : tasks) task.get();
        }
        release.countDown();
        done.await();
        assertEquals(1, peak.get());
        for (int i = 0; i < 8; i++) {
            String prefix = i + "/";
            int n = 0;
            for (String item : sent) if (item.startsWith(prefix)) assertEquals(prefix + n++, item);
            assertEquals(20, n);
        }
    }

    @Test
    void streamCopyAndWriteTimeRevocation() throws Exception {
        var revoked = new AtomicBoolean();
        var sent = new ArrayList<String>();
        var done = new CountDownLatch(1);
        var writer = writer(f -> {
            release.await();
            sent.add(f.binary() == null ? f.text() : Byte.toString(f.binary()[0]));
        });
        writer.tryEnqueue(text(STREAM_START, this, 0, "start"));
        byte[] data = {1};
        for (int i = 0; i < 2; i++) {
            writer.tryEnqueue(OutboundFrame.binary(1, data, () -> SEND, results::add));
            data[0]++;
        }
        writer.tryEnqueue(text(STREAM_END, this, 0, "end"));
        writer.tryEnqueue(new OutboundFrame(1, REPLY, this, 0, "old", null,
                () -> revoked.get() ? REPLACE_WITH_TERMINAL : SEND, results::add));
        writer.tryEnqueue(text(CONTROL, this, 0, "terminal"));
        writer.tryEnqueue(new OutboundFrame(1, PENDING, this, 1, "late", null,
                () -> revoked.get() ? DROP_STALE : SEND, r -> {
                    results.add(r);
                    done.countDown();
                }));
        revoked.set(true);
        release.countDown();
        done.await();
        assertEquals(List.of("start", "1", "2", "end", "terminal"), sent);
        assertTrue(results.containsAll(List.of(Result.REPLACE_WITH_TERMINAL, Result.STALE)));
    }

    @Test
    void sendFailureSettlesActiveAndQueuedOnce() throws Exception {
        var done = new CountDownLatch(2);
        var writer = writer(f -> {
            release.await();
            throw new IOException();
        });
        for (int i = 0; i < 2; i++) {
            writer.tryEnqueue(OutboundFrame.binary(1, new byte[1], () -> SEND, r -> {
                results.add(r);
                done.countDown();
            }));
        }
        release.countDown();
        done.await();
        assertEquals(Cause.FAILURE, writer.snapshot().cause());
        assertEquals(2, results.size());
        assertTrue(results.containsAll(List.of(Result.FAILED, Result.CLOSED)));
    }
}
