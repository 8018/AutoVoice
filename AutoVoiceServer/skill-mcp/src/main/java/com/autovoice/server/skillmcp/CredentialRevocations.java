package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import java.util.*;

/** Independent of snapshot replacement. Every retained session checks the same monotonically growing fences. */
final class CredentialRevocations {
    private volatile Map<String, Long> denied;

    private static final long MAX_AGE = java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    private final java.nio.file.Path path;
    private final java.util.function.LongSupplier clock;
    private volatile GatewayCheckpoint checkpoint;
    private volatile Long verifiedAt;

    CredentialRevocations(java.nio.file.Path path, java.util.function.LongSupplier clock) {
        this.path = path;
        this.clock = clock;
        checkpoint = GatewayCheckpoint.load(path);
        denied = checkpoint.revokedThrough();
    }

    synchronized void confirm(Map<String, Long> updates, long requestedAt) {
        validate(updates);
        merge(updates);
        // A restored manager cannot renew a lease by omitting previously observed tombstones.
        for (var entry : denied.entrySet())
            if (entry.getValue() != Long.MAX_VALUE && updates.getOrDefault(entry.getKey(), 0L) < entry.getValue())
                throw new IllegalArgumentException("revocation history regressed");
        if (verifiedAt == null || requestedAt - verifiedAt > 0) verifiedAt = requestedAt;
    }

    synchronized Map<String, Long> acknowledged() {
        if (path != null) {
            try {
                if (!checkpoint.equals(GatewayCheckpoint.load(path))) return Map.of();
            } catch (IllegalStateException unavailable) { return Map.of(); }
        }
        return checkpoint.revokedThrough();
    }

    synchronized void installed(PlatformConfig feed) {
        if (path == null || !feed.managed()) return;
        persist(checkpoint.install(feed, denied));
    }

    synchronized void observe(PlatformConfig feed) {
        var updates = new HashMap<>(feed.revokedThrough());
        for (var id : feed.revokedConnections()) {
            var version = feed.sourceRevisions().get(id);
            if (version != null && updates.getOrDefault(id, version) < version)
                throw new IllegalArgumentException("contradictory credential version");
            if (version != null) updates.putIfAbsent(id, version);
            if (!updates.containsKey(id)) throw new IllegalArgumentException("missing revoked revision");
        }
        validate(updates);
        merge(updates);
        if (path != null) {
            if (checkpoint.legacy() && (verifiedAt == null || clock.getAsLong() - verifiedAt >= MAX_AGE))
                throw new IllegalStateException("checkpoint upgrade requires fresh revocation history");
            checkpoint.verify(feed);
        }
    }

    static void validate(Map<String, Long> updates) {
        if (updates.entrySet().stream().anyMatch(e -> e.getKey().isBlank()
                || DeviceActionCatalog.isVehicleSource(e.getKey()) || e.getValue() < 1))
            throw new IllegalArgumentException("invalid credential revocation");
    }

    synchronized void revoke(String id) {
        if (id != null && !id.isBlank() && !DeviceActionCatalog.isVehicleSource(id)) merge(Map.of(id, Long.MAX_VALUE));
    }

    private void merge(Map<String, Long> updates) {
        var next = new HashMap<>(denied);
        updates.forEach((id, rev) -> next.merge(id, rev, Math::max));
        denied = Map.copyOf(next);
        persist(checkpoint.merge(denied));
    }

    private void persist(GatewayCheckpoint next) {
        if (path != null) {
            var disk = GatewayCheckpoint.load(path);
            if (!disk.equals(checkpoint) && !checkpoint.supersedes(disk))
                throw new IllegalStateException("gateway checkpoint changed independently");
            if (!disk.equals(next)) {
                next.save(path);
                if (!next.equals(GatewayCheckpoint.load(path)))
                    throw new IllegalStateException("gateway checkpoint verification failed");
            }
        }
        checkpoint = next;
    }

    Set<String> ids() { return denied.keySet(); }

    boolean expired(SkillConfig config) {
        var verified = verifiedAt;
        return path != null && (EndpointCredentials.sensitive(config.mcpUrl())
                || config.authValue() != null && !config.authValue().isBlank())
                && (verified == null || clock.getAsLong() - verified >= MAX_AGE);
    }

    boolean blocks(SkillConfig config) {
        if (expired(config)) return true;
        var through = denied.get(config.id());
        return through != null && config.updatedAt() <= through;
    }

    void check(SkillConfig config) {
        if (blocks(config)) throw new McpToolException("credential revoked for source " + config.id());
    }
}
