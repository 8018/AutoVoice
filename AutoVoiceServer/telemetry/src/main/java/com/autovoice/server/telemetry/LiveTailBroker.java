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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * In-process fan-out for {@code GET /api/v2/telemetry/live}.
 *
 * <p>The broker owns the SSE emitters. Each new subscriber first receives the recent snapshot
 * (at most {@link #SNAPSHOT_LIMIT} turns supplied by the query service) and then live updates
 * published by {@link TelemetryV2QueryService#publishTurnIds(List)} after an ingest commit.
 * Subscriber registration and every send are serialized through one broker lock, so a live
 * update can never overtake the initial snapshot.</p>
 *
 * <p>Every subscriber gets a heartbeat every 15 seconds. Completion, timeout, error and failed
 * sends all unregister the subscriber and cancel its heartbeat.</p>
 */
@Component
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"}, havingValue = "true")
public class LiveTailBroker {

    /** Contract heartbeat cadence. */
    public static final long HEARTBEAT_INTERVAL_MS = 15_000L;
    /** Maximum number of recent turns sent to a new subscriber. */
    public static final int SNAPSHOT_LIMIT = 20;

    private static final Logger log = LoggerFactory.getLogger(LiveTailBroker.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDACTED = "[redacted]";

    private final Object lock = new Object();
    private final Set<Subscriber> subscribers = new LinkedHashSet<>();
    private final ScheduledExecutorService heartbeatScheduler;
    private final long heartbeatIntervalMs;
    private volatile boolean closed;

    public LiveTailBroker() {
        this(HEARTBEAT_INTERVAL_MS);
    }

    /** Package-visible constructor so tests can use a short heartbeat interval. */
    LiveTailBroker(long heartbeatIntervalMs) {
        this.heartbeatIntervalMs = Math.max(1L, heartbeatIntervalMs);
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "telemetry-live-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Creates an unbounded SseEmitter, registers it with the broker, sends the filtered initial
     * snapshot synchronously and returns the emitter to Spring MVC.
     *
     * @param device        optional device filter (blank/null means all devices)
     * @param flavor        optional app flavor filter (blank/null means all flavors)
     * @param initialTurns  recent facts from the query service (may be null)
     * @param rawAuthorized true only for admin requests when transcript capture is enabled
     */
    public SseEmitter subscribe(String device, String flavor,
                                List<Map<String, Object>> initialTurns, boolean rawAuthorized) {
        SseEmitter emitter = new SseEmitter(0L);
        register(emitter, device, flavor, initialTurns, rawAuthorized);
        return emitter;
    }

    /**
     * Registers an existing emitter. Unlike {@link #subscribe} this lets tests supply a
     * capturing SseEmitter subclass.
     */
    public void register(SseEmitter emitter, String device, String flavor,
                         List<Map<String, Object>> initialTurns, boolean rawAuthorized) {
        Subscriber subscriber = new Subscriber(emitter, normalizeFilter(device), normalizeFilter(flavor),
                rawAuthorized);
        emitter.onCompletion(() -> remove(subscriber));
        emitter.onTimeout(() -> {
            remove(subscriber);
            completeQuietly(subscriber);
        });
        emitter.onError(error -> remove(subscriber));

        synchronized (lock) {
            if (closed) {
                completeQuietly(subscriber);
                return;
            }
            subscribers.add(subscriber);
            // Snapshot first. While this lock is held no publish can overtake these events.
            if (initialTurns != null) {
                for (Map<String, Object> turn : initialTurns) {
                    if (matches(subscriber, turn)) sendTurn(subscriber, turn);
                }
            }
            subscriber.heartbeat = heartbeatScheduler.scheduleAtFixedRate(
                    () -> heartbeat(subscriber), heartbeatIntervalMs, heartbeatIntervalMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Publishes updated TurnSummary maps to every matching subscriber. Called only for committed
     * ingest batches; a publish with no subscriber is a cheap no-op.
     */
    public void publish(List<Map<String, Object>> turns) {
        if (turns == null || turns.isEmpty()) return;
        synchronized (lock) {
            if (subscribers.isEmpty()) return;
            for (Subscriber subscriber : new ArrayList<>(subscribers)) {
                for (Map<String, Object> turn : turns) {
                    if (matches(subscriber, turn)) sendTurn(subscriber, turn);
                }
            }
        }
    }

    /** Number of attached subscribers (test/observability helper). */
    public int subscriberCount() {
        synchronized (lock) {
            return subscribers.size();
        }
    }

    private void sendTurn(Subscriber subscriber, Map<String, Object> turn) {
        Map<String, Object> payload = subscriber.rawAuthorized ? turn : redact(turn);
        String json;
        try {
            json = JSON.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("failed to serialize live turn {}: {}", turn.get("turnId"), e.toString());
            return;
        }
        send(subscriber, "turn", json);
    }

    private void heartbeat(Subscriber subscriber) {
        synchronized (lock) {
            if (!subscribers.contains(subscriber)) return;
            try {
                String json = JSON.writeValueAsString(Map.of("asOfMs", System.currentTimeMillis()));
                send(subscriber, "heartbeat", json);
            } catch (Exception e) {
                // A failing heartbeat must never suppress future scheduled runs.
                log.debug("live heartbeat serialization failed: {}", e.toString());
            }
        }
    }

    private void send(Subscriber subscriber, String event, String json) {
        try {
            subscriber.emitter.send(SseEmitter.event().name(event).data(json));
        } catch (Exception e) {
            // Typical cause: the client went away. Drop the subscriber; the ingest side must
            // never be affected by a dead SSE connection.
            log.debug("live subscriber {} send failed: {}", subscriber.id, e.toString());
            remove(subscriber);
            completeQuietly(subscriber);
        }
    }

    private void remove(Subscriber subscriber) {
        synchronized (lock) {
            if (subscribers.remove(subscriber) && subscriber.heartbeat != null) {
                subscriber.heartbeat.cancel(false);
            }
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
        List<Subscriber> current;
        synchronized (lock) {
            closed = true;
            current = new ArrayList<>(subscribers);
            subscribers.clear();
            for (Subscriber subscriber : current) {
                if (subscriber.heartbeat != null) subscriber.heartbeat.cancel(false);
            }
        }
        for (Subscriber subscriber : current) completeQuietly(subscriber);
        heartbeatScheduler.shutdownNow();
    }

    private static final class Subscriber {
        final long id;
        final SseEmitter emitter;
        final String device;
        final String flavor;
        final boolean rawAuthorized;
        ScheduledFuture<?> heartbeat;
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
