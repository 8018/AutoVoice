package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import java.util.*;

/** Independent of snapshot replacement. Every retained session checks the same monotonically growing fences. */
final class CredentialRevocations {
    private volatile Map<String, Long> denied = Map.of();

    synchronized void observe(PlatformConfig feed) {
        var updates = new HashMap<>(feed.revokedThrough());
        for (var id : feed.revokedConnections()) {
            var version = feed.sourceRevisions().get(id);
            if (version != null && updates.getOrDefault(id, version) < version)
                throw new IllegalArgumentException("contradictory credential version");
            if (version != null) updates.putIfAbsent(id, version);
            if (!updates.containsKey(id)) throw new IllegalArgumentException("missing revoked revision");
        }
        if (updates.entrySet().stream().anyMatch(e -> e.getKey().isBlank()
                || DeviceActionCatalog.isVehicleSource(e.getKey()) || e.getValue() < 1))
            throw new IllegalArgumentException("invalid credential revocation");
        merge(updates);
    }

    synchronized void revoke(String id) {
        if (id != null && !id.isBlank()) merge(Map.of(id, Long.MAX_VALUE));
    }

    private void merge(Map<String, Long> updates) {
        if (updates.isEmpty()) return;
        var next = new HashMap<>(denied);
        updates.forEach((id, rev) -> next.merge(id, rev, Math::max));
        denied = Map.copyOf(next);
    }

    Set<String> ids() { return denied.keySet(); }

    boolean blocks(SkillConfig config) {
        var through = denied.get(config.id());
        return through != null && config.updatedAt() <= through;
    }

    void check(SkillConfig config) {
        if (blocks(config)) throw new McpToolException("credential revoked for source " + config.id());
    }
}
