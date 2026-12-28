package com.autovoice.server.telemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * In-process fan-out for {@code GET /api/v2/telemetry/live}.
 *
 * <p>The broker owns the SSE emitters. Each new subscriber first receives the recent snapshot
 * (at most {@link #SNAPSHOT_LIMIT} turns supplied by the query service) and then live updates
 * published by {@link CommittedTurnPublisher#publishTurnIds(List)} after an ingest commit.
 * Only enqueueing takes the broker lock. Each subscriber has a single ordered sender
 * for its snapshot, live updates and heartbeat. Even an uninterruptible socket write
 * consumes only its own slot until the container releases it.</p>
 *
 * <p>Every subscriber gets a heartbeat every 15 seconds. Completion, timeout, error and failed
 * sends all unregister the subscriber and cancel its heartbeat.</p>
 */
@Component
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"}, havingValue = "true")
public class LiveTailBroker implements TelemetryV2LivePublisher.Subscriptions {

    /** Contract heartbeat cadence. */
    public static final long HEARTBEAT_INTERVAL_MS = 15_000L;
    /** Maximum number of recent turns sent to a new subscriber. */
    public static final int SNAPSHOT_LIMIT = 20;

    private static final Logger log = LoggerFactory.getLogger(LiveTailBroker.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDACTED = "[redacted]";

    private final Object lock = new Object();
    private final Set<Subscriber> subscribers = new LinkedHashSet<>();
    // Allow a full ingest batch plus its snapshot. Disconnect on overflow so the
    // existing Live Tail reconnect fetches a fresh snapshot instead of showing a silent gap.
    static final int MAX_PENDING = 1024;
    static final int MAX_SENDERS = 32;
    private final Semaphore slots = new Semaphore(MAX_SENDERS);
    private final long heartbeatNanos;
    private boolean closed;

    public LiveTailBroker() {
        this(HEARTBEAT_INTERVAL_MS);
    }

    LiveTailBroker(long heartbeatIntervalMs) {
        heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, heartbeatIntervalMs));
    }

    /**
     * Creates an unbounded SseEmitter, registers it with the broker, queues the filtered initial
     * snapshot and returns a handle to this emitter only.
     *
     * @param device        optional device filter (blank/null means all devices)
     * @param flavor        optional app flavor filter (blank/null means all flavors)
     * @param initialTurns  recent facts from the query service (may be null)
     * @param rawAuthorized true only for admin requests when transcript capture is enabled
     */
    @Override
    public TelemetryV2LivePublisher.Subscription subscribe(String device, String flavor,
                                List<Map<String, Object>> initialTurns, boolean rawAuthorized) {
        SseEmitter emitter = new SseEmitter(0L);
        return register(emitter, device, flavor, initialTurns, rawAuthorized);
    }

    /**
     * Registers an existing emitter. Unlike {@link #subscribe} this lets tests supply a
     * capturing SseEmitter subclass.
     */
    public TelemetryV2LivePublisher.Subscription register(SseEmitter emitter, String device, String flavor,
                         List<Map<String, Object>> initialTurns, boolean rawAuthorized) {
        Subscriber subscriber = new Subscriber(emitter, normalizeFilter(device), normalizeFilter(flavor),
                rawAuthorized);
        var handle = new TelemetryV2LivePublisher.Subscription() {
            @Override public SseEmitter emitter() { return emitter; }
            @Override public void close() { remove(subscriber); }
        };
        emitter.onCompletion(handle::close);
        emitter.onTimeout(handle::close);
        emitter.onError(error -> handle.close());

        synchronized (lock) {
            if (!closed && slots.tryAcquire()) {
                subscribers.add(subscriber);
                if (initialTurns != null) enqueue(subscriber, initialTurns);
                Thread.ofPlatform().daemon().name("telemetry-live-" + subscriber.id)
                        .start(() -> deliver(subscriber));
                return handle;
            }
        }
        // Rejected before attachment. No writes are in flight for this emitter.
        completeQuietly(subscriber);
        return handle;
    }

    public void publish(List<Map<String, Object>> turns) {
        if (turns == null || turns.isEmpty()) return;
        synchronized (lock) {
            for (Subscriber subscriber : new ArrayList<>(subscribers)) enqueue(subscriber, turns);
        }
    }

    private void enqueue(Subscriber subscriber, List<Map<String, Object>> turns) {
        for (var turn : turns) {
            if (matches(subscriber, turn) && !subscriber.pending.offer(turn)) {
                remove(subscriber);
                break;
            }
        }
    }

    public int subscriberCount() {
        synchronized (lock) {
            return subscribers.size();
        }
    }

    private void deliver(Subscriber subscriber) {
        try {
            long nextHeartbeat = System.nanoTime() + heartbeatNanos;
            while (!subscriber.cancelled) {
                long remaining = nextHeartbeat - System.nanoTime();
                var turn = remaining > 0 ? subscriber.pending.poll(remaining, TimeUnit.NANOSECONDS) : null;
                if (subscriber.cancelled) break;
                String event = turn == null ? "heartbeat" : "turn";
                var payload = turn == null ? Map.of("asOfMs", System.currentTimeMillis())
                        : subscriber.rawAuthorized ? turn : redact(turn);
                String json = JSON.writeValueAsString(payload);
                if (subscriber.cancelled) break;
                subscriber.emitter.send(SseEmitter.event().name(event).data(json));
                if (turn == null) nextHeartbeat = System.nanoTime() + heartbeatNanos;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("live subscriber {} send failed: {}", subscriber.id, e.toString());
        } finally {
            remove(subscriber);
            // complete() can take the same socket lock as send(). Only the sender calls it.
            completeQuietly(subscriber);
            slots.release();
        }
    }

    private void remove(Subscriber subscriber) {
        synchronized (lock) {
            if (!subscribers.remove(subscriber)) return;
            subscriber.cancelled = true;
            subscriber.pending.clear();
            subscriber.pending.offer(Map.of()); // wake a sender waiting for the next heartbeat
        }
    }

    private static void completeQuietly(Subscriber subscriber) {
        try {
            subscriber.emitter.complete();
        } catch (Exception ignored) {
            // already completed / container gone
        }
    }

    private static boolean matches(Subscriber subscriber, Map<String, Object> turn) {
        if (subscriber.device != null && !subscriber.device.equals(turn.get("deviceId"))) return false;
        if (subscriber.flavor != null && !subscriber.flavor.equals(turn.get("appFlavor"))) return false;
        return true;
    }

    /** Live Tail is readable by viewers, so transcripts are redacted per subscriber unless raw was authorized. */
    private static Map<String, Object> redact(Map<String, Object> turn) {
        boolean cloud = nonBlank(turn.get("asrCloud"));
        boolean local = nonBlank(turn.get("asrLocal"));
        boolean reply = nonBlank(turn.get("replyText"));
        if (!cloud && !local && !reply) return turn;
        Map<String, Object> copy = new LinkedHashMap<>(turn);
        if (cloud) copy.put("asrCloud", REDACTED);
        if (local) copy.put("asrLocal", REDACTED);
        if (reply) copy.put("replyText", REDACTED);
        return copy;
    }

    private static boolean nonBlank(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    private static String normalizeFilter(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Stops all heartbeats and completes connected streams (Spring bean shutdown / tests). */
    @PreDestroy
    public void close() {
        synchronized (lock) {
            closed = true;
            for (Subscriber subscriber : new ArrayList<>(subscribers)) remove(subscriber);
        }
    }

    private static final class Subscriber {
        final long id;
        final SseEmitter emitter;
        final String device;
        final String flavor;
        final boolean rawAuthorized;
        final ArrayBlockingQueue<Map<String, Object>> pending = new ArrayBlockingQueue<>(MAX_PENDING);
        volatile boolean cancelled;
        private static final java.util.concurrent.atomic.AtomicLong SEQUENCE =
                new java.util.concurrent.atomic.AtomicLong();

        Subscriber(SseEmitter emitter, String device, String flavor, boolean rawAuthorized) {
            this.id = SEQUENCE.incrementAndGet();
            this.emitter = emitter;
            this.device = device;
            this.flavor = flavor;
            this.rawAuthorized = rawAuthorized;
        }
    }
}
