package com.autovoice.server.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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

    @Test
    void snapshotIsFilteredThenLiveUpdatesUseDeviceAndFlavorFiltersAndRedactPerSubscriber() {
        LiveTailBroker broker = newBroker(60_000L);
        CapturingEmitter viewer = new CapturingEmitter();
        broker.register(viewer, "d1", "open", List.of(
                turn("t1", "d1", "open", "secret cloud", "secret local"),
                turn("t2", "d2", "open", null, null)), false);
        assertEquals(1, broker.subscriberCount());
        assertEquals(1, viewer.events.size());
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
        assertEquals(1, flavorOnly.events.size());
        assertTrue(flavorOnly.events.get(0).contains("\"turnId\":\"t3\""));

        CapturingEmitter admin = new CapturingEmitter();
        broker.register(admin, null, null, List.of(
                turn("t5", "d9", "iflytek", "raw cloud secret", null)), true);
        assertTrue(admin.events.get(0).contains("raw cloud secret"));
        assertFalse(admin.events.get(0).contains("[redacted]"));
        assertEquals(3, broker.subscriberCount());

        broker.publish(List.of(
                turn("la", "d1", "open", "live secret", null),
                turn("lb", "d1", "iflytek", null, null),
                turn("lc", "d2", "iflytek", null, null)));

        assertEquals(2, viewer.events.size());
        assertTrue(viewer.events.get(1).contains("\"turnId\":\"la\""));
        assertTrue(viewer.events.get(1).contains("\"asrCloud\":\"[redacted]\""));
        assertFalse(viewer.events.get(1).contains("live secret"));
        assertEquals(3, flavorOnly.events.size());
        assertTrue(flavorOnly.events.get(1).contains("\"turnId\":\"lb\""));
        assertTrue(flavorOnly.events.get(2).contains("\"turnId\":\"lc\""));
        assertEquals(4, admin.events.size());
        assertTrue(admin.events.get(1).contains("\"turnId\":\"la\""));
        assertTrue(admin.events.get(1).contains("live secret"));

        // Null/empty publishes and non-matching updates are no-ops.
        broker.publish(null);
        broker.publish(List.of());
        broker.publish(List.of(turn("other", "dX", "unknown", null, null)));
        assertEquals(2, viewer.events.size()); // device d1 + flavor open
        assertEquals(3, flavorOnly.events.size()); // flavor iflytek
        // The admin subscriber has no device/flavor filter, so it receives every turn.
        assertEquals(5, admin.events.size());
        assertTrue(admin.events.get(4).contains("\"turnId\":\"other\""));
        assertEquals(3, broker.subscriberCount());
    }

    @Test
    void failedSendUnregistersSubscriberAndNeverThrowsToPublisher() {
        LiveTailBroker broker = newBroker(60_000L);
        CapturingEmitter emitter = new CapturingEmitter();
        broker.register(emitter, null, null, List.of(turn("t1", "d1", "open", null, null)), false);
        assertEquals(1, emitter.events.size());
        assertEquals(1, broker.subscriberCount());

        emitter.failOnSend = true;
        broker.publish(List.of(turn("t2", "d1", "open", null, null)));
        assertEquals(0, broker.subscriberCount());
        // Further publishes must stay silent and harmless.
        broker.publish(List.of(turn("t3", "d1", "open", null, null)));
        assertEquals(1, emitter.events.size());
        assertTrue(emitter.completed);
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
        assertTrue(emitter.completed);
        int countAfterClose = emitter.events.size();
        Thread.sleep(120);
        assertEquals(countAfterClose, emitter.events.size(), "heartbeat scheduler must stop after close");

        // Registering after close completes the emitter immediately and attaches nothing.
        CapturingEmitter late = new CapturingEmitter();
        broker.register(late, null, null, List.of(turn("t1", "d1", "open", null, null)), false);
        assertEquals(0, broker.subscriberCount());
        assertTrue(late.completed);
        assertEquals(0, late.events.size());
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
