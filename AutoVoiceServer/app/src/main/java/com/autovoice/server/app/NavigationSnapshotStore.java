package com.autovoice.server.app;

import com.autovoice.server.businesscatalog.NavigationTurns.Connection;
import com.autovoice.server.contracts.StageGate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;

/** A query reference is valid only for its original transport session and epoch. */
final class NavigationSnapshotStore<T> {
    private static final Duration TTL = Duration.ofMinutes(3);
    private static final int MAX_SNAPSHOTS = 2048;

    record Snapshot<T>(String session, String epoch, T read, Instant expires) {}

    private final Clock clock;
    private final LinkedHashMap<String, Snapshot<T>> snapshots = new LinkedHashMap<>();

    NavigationSnapshotStore(Clock clock) {
        this.clock = clock;
    }

    Instant deadline() { return clock.instant().plus(TTL); }

    boolean expired(Snapshot<T> snapshot) {
        return !clock.instant().isBefore(snapshot.expires());
    }

    synchronized void publish(String ref, Connection connection, T read, Instant expires, StageGate gate) {
        gate.start();
        Instant now = clock.instant();
        snapshots.values().removeIf(entry -> !now.isBefore(entry.expires()));
        if (!now.isBefore(expires)) return;
        if (snapshots.size() >= MAX_SNAPSHOTS) snapshots.pollFirstEntry();
        snapshots.put(ref, new Snapshot<>(connection.sessionId(), connection.epoch(), read, expires));
    }

    synchronized Snapshot<T> find(Connection connection, String ref) {
        var entry = snapshots.get(ref);
        if (entry == null || !connection.sessionId().equals(entry.session())
                || !connection.epoch().equals(entry.epoch()) || expired(entry)) return null;
        return entry;
    }

    synchronized int size() { return snapshots.size(); }
}
