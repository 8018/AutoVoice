package com.autovoice.server.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.autovoice.server.telemetry.TelemetryV2TestSupport.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the in-process Live Tail fan-out (no Spring context needed). */
class LiveTailBrokerTest {

    private final List<LiveTailBroker> opened = new ArrayList<>();

    @AfterEach
    void closeBrokers() {
        for (LiveTailBroker broker : opened) broker.close();
    }

    private LiveTailBroker newBroker(long heartbeatMs) {
        LiveTailBroker broker = new LiveTailBroker(heartbeatMs);
        opened.add(broker);
        return broker;
    }

    private static Map<String, Object> turn(String id, String device, String flavor,
                                            String asrCloud, String asrLocal) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("turnId", id);
        m.put("deviceId", device);
        m.put("appFlavor", flavor);
        m.put("asrCloud", asrCloud);
        m.put("asrLocal", asrLocal);
        m.put("ttfrMs", 100L);
        return m;
    }

    private static final class BlockedEmitter extends SseEmitter {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch completed = new CountDownLatch(1);
        final AtomicInteger sends = new AtomicInteger();

        @Override public synchronized void send(SseEventBuilder builder) {
            sends.incrementAndGet();
            entered.countDown();
            // Simulate an uninterruptible socket write, including a locked complete().
            while (release.getCount() > 0) {
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("socket timeout");
                } catch (InterruptedException ignored) {}
            }
        }

        @Override public synchronized void complete() {
            completed.countDown();
        }
    }

    @Test
    void slowSocketCannotBlockOtherSubscribersOrWriterShutdown(@TempDir Path dir) throws Exception {
        var db = dir.resolve("slow.db");
        var props = props(db, false);
        var broker = newBroker(60_000L);
        var slow = new BlockedEmitter();
        var fast = new CapturingEmitter();
        var queries = new TelemetryV2QueryService(props);
        var owner = new TelemetryService(props);
        var pipeline = owner.v2Pipeline();
        pipeline.setLivePublisher(new CommittedTurnPublisher(queries, broker));
        broker.register(slow, null, null, List.of(), false);
        broker.register(fast, null, null, List.of(), false);
        try {
            assertTrue(pipeline.submit(envelope(ev("a", "one", "utterance_start", 1L, null).build())));
            assertTrue(slow.entered.await(5, TimeUnit.SECONDS));
            assertTrue(pipeline.submit(envelope(ev("b", "two", "utterance_start", 2L, null).build())));
            assertTrue(pipeline.awaitIdle(3000), "second batch stalled behind SSE");
            await().until(() -> fast.events.size() == 2);
            assertTrue(fast.events.get(0).contains("one"));
            assertTrue(fast.events.get(1).contains("two"));
            assertTrue(Thread.startVirtualThread(owner::close).join(Duration.ofSeconds(3)));
            assertEquals(2, count(db, "SELECT COUNT(*) FROM v2_raw_events"));
            assertEquals(0, broker.subscriberCount());
            assertTrue(Thread.startVirtualThread(broker::close).join(Duration.ofSeconds(3)));
        } finally {
            slow.release.countDown();
            owner.close();
            queries.closeSummaryRefresher();
        }
        assertTrue(slow.completed.await(3, TimeUnit.SECONDS));
        assertEquals(1, slow.sends.get(), "discard pending notifications on shutdown");
    }

    @Test
    void overflowDetachesInsteadOfSilentlySkippingUpdatesAndReconnectGetsSnapshot() throws Exception {
        var broker = newBroker(60_000L);
        var slow = new BlockedEmitter();
        var first = turn("first", "d1", "open", null, null);
        broker.register(slow, null, null, List.of(first), false);
        try {
            assertTrue(slow.entered.await(3, TimeUnit.SECONDS));
            broker.publish(java.util.Collections.nCopies(LiveTailBroker.MAX_PENDING + 1, first));
            assertEquals(0, broker.subscriberCount());
            var retry = new CapturingEmitter();
            broker.register(retry, null, null, List.of(turn("latest", "d1", "open", null, null)), false);
            broker.publish(List.of(turn("next", "d1", "open", null, null)));
            await().until(() -> retry.events.size() == 2);
            assertTrue(retry.events.get(0).contains("latest"));
            assertTrue(retry.events.get(1).contains("next"));
        } finally {
            slow.release.countDown();
        }
        assertTrue(slow.completed.await(3, TimeUnit.SECONDS));
        assertEquals(1, slow.sends.get());
    }

    @Test
    void cancelledBlockedSocketStillCountsAgainstSenderLimit() throws Exception {
        var broker = newBroker(60_000L);
        var slow = new BlockedEmitter();
        var handle = broker.register(slow, null, null, List.of(turn("a", "d", "open", null, null)), false);
        try {
            assertTrue(slow.entered.await(3, TimeUnit.SECONDS));
            assertTrue(Thread.startVirtualThread(handle::close).join(Duration.ofSeconds(3)));
            for (int i = 1; i < LiveTailBroker.MAX_SENDERS; i++) {
                broker.register(new CapturingEmitter(), null, null, List.of(), false);
            }
            var rejected = new CapturingEmitter();
            broker.register(rejected, null, null, List.of(), false);
            assertTrue(rejected.completed);
            assertEquals(LiveTailBroker.MAX_SENDERS - 1, broker.subscriberCount());
        } finally {
            slow.release.countDown();
        }
        assertTrue(slow.completed.await(3, TimeUnit.SECONDS));
        await().until(() -> {
            broker.register(new CapturingEmitter(), null, null, List.of(), false);
            return broker.subscriberCount() == LiveTailBroker.MAX_SENDERS;
        });
    }

    @Test
    void closingOneHandleTwiceLeavesOtherStreamsLive() {
        LiveTailBroker broker = newBroker(60_000L);
        CapturingEmitter first = new CapturingEmitter();
        CapturingEmitter second = new CapturingEmitter();
        var handle = broker.register(first, null, null, List.of(), false);
        broker.register(second, null, null, List.of(), false);
        assertEquals(first, handle.emitter());
        handle.close();
        handle.close();
        broker.publish(List.of(turn("active", "d1", "open", null, null)));
        await().until(() -> first.completed);
        assertTrue(first.events.isEmpty());
        assertEquals(1, broker.subscriberCount());
        await().untilAsserted(() -> assertEquals(1, second.events.size()));
    }

    @Test
    void snapshotIsFilteredThenLiveUpdatesUseDeviceAndFlavorFiltersAndRedactPerSubscriber() {
        LiveTailBroker broker = newBroker(60_000L);
        CapturingEmitter viewer = new CapturingEmitter();
        broker.register(viewer, "d1", "open", List.of(
                turn("t1", "d1", "open", "secret cloud", "secret local"),
                turn("t2", "d2", "open", null, null)), false);
        assertEquals(1, broker.subscriberCount());
        await().untilAsserted(() -> assertEquals(1, viewer.events.size()));
        String snapshot = viewer.events.get(0);
        assertTrue(snapshot.contains("event:turn"), snapshot);
        assertTrue(snapshot.contains("data:"), snapshot);
        assertTrue(snapshot.contains("\"turnId\":\"t1\""), snapshot);
        assertTrue(snapshot.contains("\"asrCloud\":\"[redacted]\""), snapshot);
        assertTrue(snapshot.contains("\"asrLocal\":\"[redacted]\""), snapshot);
        assertFalse(snapshot.contains("secret cloud"), snapshot);
        assertFalse(snapshot.contains("secret local"), snapshot);
        assertFalse(snapshot.contains("\"turnId\":\"t2\""), snapshot);

        CapturingEmitter flavorOnly = new CapturingEmitter();
        broker.register(flavorOnly, null, "iflytek", List.of(
                turn("t3", "d1", "iflytek", null, null),
                turn("t4", "d2", "open", null, null)), false);
        await().untilAsserted(() -> assertEquals(1, flavorOnly.events.size()));
        assertTrue(flavorOnly.events.get(0).contains("\"turnId\":\"t3\""));

        CapturingEmitter admin = new CapturingEmitter();
        broker.register(admin, null, null, List.of(
                turn("t5", "d9", "iflytek", "raw cloud secret", null)), true);
        await().until(() -> !admin.events.isEmpty());
        assertTrue(admin.events.get(0).contains("raw cloud secret"));
        assertFalse(admin.events.get(0).contains("[redacted]"));
        assertEquals(3, broker.subscriberCount());

        broker.publish(List.of(
                turn("la", "d1", "open", "live secret", null),
                turn("lb", "d1", "iflytek", null, null),
                turn("lc", "d2", "iflytek", null, null)));

        await().untilAsserted(() -> assertEquals(2, viewer.events.size()));
        assertTrue(viewer.events.get(1).contains("\"turnId\":\"la\""));
        assertTrue(viewer.events.get(1).contains("\"asrCloud\":\"[redacted]\""));
        assertFalse(viewer.events.get(1).contains("live secret"));
        await().untilAsserted(() -> assertEquals(3, flavorOnly.events.size()));
        assertTrue(flavorOnly.events.get(1).contains("\"turnId\":\"lb\""));
        assertTrue(flavorOnly.events.get(2).contains("\"turnId\":\"lc\""));
        await().untilAsserted(() -> assertEquals(4, admin.events.size()));
        assertTrue(admin.events.get(1).contains("\"turnId\":\"la\""));
        assertTrue(admin.events.get(1).contains("live secret"));

        // Null/empty publishes and non-matching updates are no-ops.
        broker.publish(null);
        broker.publish(List.of());
        broker.publish(List.of(turn("other", "dX", "unknown", null, null)));
        await().untilAsserted(() -> assertEquals(2, viewer.events.size())); // device d1 + flavor open
        await().untilAsserted(() -> assertEquals(3, flavorOnly.events.size())); // flavor iflytek
        // The admin subscriber has no device/flavor filter, so it receives every turn.
        await().untilAsserted(() -> assertEquals(5, admin.events.size()));
        assertTrue(admin.events.get(4).contains("\"turnId\":\"other\""));
        assertEquals(3, broker.subscriberCount());
    }

    @Test
    void failedSendUnregistersSubscriberAndNeverThrowsToPublisher() {
        LiveTailBroker broker = newBroker(60_000L);
        CapturingEmitter emitter = new CapturingEmitter();
        broker.register(emitter, null, null, List.of(turn("t1", "d1", "open", null, null)), false);
        await().untilAsserted(() -> assertEquals(1, emitter.events.size()));
        assertEquals(1, broker.subscriberCount());

        emitter.failOnSend = true;
        broker.publish(List.of(turn("t2", "d1", "open", null, null)));
        await().until(() -> broker.subscriberCount() == 0);
        // Further publishes must stay silent and harmless.
        broker.publish(List.of(turn("t3", "d1", "open", null, null)));
        await().untilAsserted(() -> assertEquals(1, emitter.events.size()));
        await().until(() -> emitter.completed);
    }

    @Test
    void heartbeatEventCarriesAsOfMsAndCloseCleansUpSubscribers() throws Exception {
        LiveTailBroker broker = newBroker(25L);
        CapturingEmitter emitter = new CapturingEmitter();
        broker.register(emitter, null, null, List.of(), false);
        assertTrue(emitter.heartbeatSeen.await(3, TimeUnit.SECONDS), "heartbeat should fire every interval");
        String heartbeat = emitter.events.stream().filter(e -> e.contains("event:heartbeat")).findFirst()
                .orElseThrow();
        assertTrue(heartbeat.contains("data:"), heartbeat);
        assertTrue(heartbeat.contains("\"asOfMs\":"), heartbeat);
        assertTrue(heartbeat.matches("(?s).*\"asOfMs\":\\d+.*"), heartbeat);

        broker.close();
        assertEquals(0, broker.subscriberCount());
        await().until(() -> emitter.completed);
        int countAfterClose = emitter.events.size();
        Thread.sleep(120);
        assertEquals(countAfterClose, emitter.events.size(), "heartbeat scheduler must stop after close");

        // Registering after close completes the emitter immediately and attaches nothing.
        CapturingEmitter late = new CapturingEmitter();
        broker.register(late, null, null, List.of(turn("t1", "d1", "open", null, null)), false);
        assertEquals(0, broker.subscriberCount());
        assertTrue(late.completed);
        await().untilAsserted(() -> assertEquals(0, late.events.size()));
    }

    private static final class CapturingEmitter extends SseEmitter {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch heartbeatSeen = new CountDownLatch(1);
        volatile boolean failOnSend;
        volatile boolean completed;

        CapturingEmitter() {
            super(0L);
        }

        @Override
        public synchronized void send(SseEventBuilder builder) throws IOException {
            if (failOnSend) throw new IOException("client gone");
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType part : builder.build()) {
                sb.append(part.getData());
            }
            String event = sb.toString();
            events.add(event);
            if (event.contains("event:heartbeat")) heartbeatSeen.countDown();
        }

        @Override
        public synchronized void complete() {
            completed = true;
            super.complete();
        }
    }
}
