package com.autovoice.server.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.RejectedExecutionException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Duplicate suppression and delayed release of owners whose replies may still be queued. */
final class GatewayTurnRetention {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayTurnRetention.class);
    private static final long TURN_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(2);
    record TurnKey(String ownerId, String utteranceId) {}
    private final ScheduledExecutorService scheduler;

    /** Short-lived duplicate marker. Duplicate turns are rejected; business replies are never replayed. */
    private final ConcurrentMap<TurnKey, Long> completedTurns = new ConcurrentHashMap<>();
    /** Accepted explicit text IDs are never replayed, including after reconnect. */
    private final ConcurrentMap<TurnKey, Long> acceptedTextRequests = new ConcurrentHashMap<>();

    GatewayTurnRetention(ScheduledExecutorService scheduler) {
        this.scheduler = scheduler;
    }

    void clear() {
        completedTurns.clear();
        acceptedTextRequests.clear();
    }

    static TurnKey key(GatewayConnection st, String id) {
        return new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), id);
    }

    record Reservation(TurnKey key, long token) {}

    Reservation reserveText(GatewayConnection st, String requestId) {
        var key = key(st, requestId);
        long token = System.nanoTime();
        return acceptedTextRequests.putIfAbsent(key, token) == null ? new Reservation(key, token) : null;
    }

    void release(Reservation reservation, boolean delayed) {
        Runnable remove = () -> acceptedTextRequests.remove(reservation.key(), reservation.token());
        if (delayed) schedule(remove);
        else remove.run();
    }

    void markCompleted(TurnKey key) {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TURN_CACHE_TTL_MS);
        completedTurns.put(key, until);
        schedule(() -> completedTurns.remove(key, until));
    }

    boolean completed(GatewayConnection st, String id) {
        return completed(key(st, id));
    }

    boolean completed(TurnKey key) {
        Long until = completedTurns.get(key);
        if (until == null) return false;
        if (until > System.nanoTime()) return true;
        completedTurns.remove(key, until);
        return false;
    }

    // Admission can retire before the writer claims the result. Owners survive both phases.
    static boolean inFlight(GatewayConnection st, String id, String segment, String request) {
        if (id == null || segment == null || segment.isBlank()) return false;
        synchronized (st.turns) {
            for (var entry : st.owners.entrySet()) {
                var ref = entry.getKey();
                if (ref.epoch() == st.epoch && id.equals(ref.utteranceId()) && segment.equals(ref.segmentId())
                        && Objects.equals(request, ref.requestId()))
                    return entry.getValue().completion().awaitingCommit();
            }
            return false;
        }
    }

    private void schedule(Runnable cleanup) {
        try { scheduler.schedule(() -> Thread.startVirtualThread(cleanup), TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS); }
        catch (RejectedExecutionException stopped) { LOG.debug("gateway scheduler stopped", stopped); }
    }

    void schedulePermitCleanup(GatewayConnection st, TurnRef ref) {
        var weak = new java.lang.ref.WeakReference<>(st);
        schedule(() -> {
            var connection = weak.get();
            if (connection == null) return;
            var change = connection.turns.cleanup(ref);
            if (change.ref() != ref) return;
            change.wake();
            connection.travelReady.remove(ref.utteranceId(), change.permit());
            var owner = connection.owners.remove(ref);
            if (owner != null) owner.release().getAsBoolean();
        });
    }

}
