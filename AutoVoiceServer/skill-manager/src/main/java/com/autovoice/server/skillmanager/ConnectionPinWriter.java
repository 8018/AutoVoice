package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.SkillConfig;
import java.util.TreeMap;

/** Bind release and revision identity in the publishing transaction, never on runtime reads. */
record ConnectionPinWriter(SkillPlatformStore store) {
    void freeze(RuntimeManifest manifest) {
        store.legacy().requireTransaction();
        var pins = new TreeMap<String, String>();
        for (var cfg : new PublishedConnections(ReleaseSnapshots.view(store)).resolve(manifest, store.revocationWatermarks())) {
            var row = store.connectionRevision(cfg.id(), Math.toIntExact(cfg.updatedAt()));
            // v1 did not bind addresses or tool settings. Verify once against a second projection,
            // then preserve that independent binding even after newer drafts and releases supersede it.
            var key = "platform_pinned_revision_" + cfg.id() + "_" + cfg.updatedAt();
            var previous = store.setting(key, null);
            if (previous == null) {
                if (!row.credentialVersion().startsWith("v2:") && !corroborated(cfg, row))
                    throw SkillPlatformRules.conflict("历史连接缺少独立核验: " + cfg.id());
                store.setSetting(key, row.credentialDigest());
            } else if (!previous.equals(row.credentialDigest())) {
                throw SkillPlatformRules.conflict("历史连接指纹不一致: " + cfg.id());
            }
            pins.put(cfg.id(), cfg.fingerprint(manifest.releaseId()));
        }
        var key = PublishedConnections.key(manifest);
        if (store.setting(key, null) != null) throw SkillPlatformRules.conflict("连接指纹已冻结");
        store.setSetting(key, SkillPlatformModel.canonical(pins));
    }

    private boolean corroborated(SkillConfig cfg, SkillPlatformModel.ConnectionRevision row) {
        var current = store.connection(row.id());
        if (current != null && current.revision() == row.revision() && !row.equals(current)) return false;
        var copy = store.legacy().findById(row.id());
        if (copy == null || copy.updatedAt() != row.revision()) return row.equals(current);
        return cfg.equals(new SkillConfig(copy.id(), copy.name(), copy.description(), copy.scope(), copy.mcpUrl(),
                copy.authHeader(), copy.authValue(), copy.toolsJson(), copy.enabled(), copy.updatedAt(),
                copy.capabilities(), cfg.releaseId()));
    }

    /** One-time #259 upgrade. Do not re-pin an absent or changed binding on ordinary startup or GET. */
    void upgrade(PlatformManifests manifests) {
        store.legacy().serializedTransaction(() -> {
            if (store.setting("platform_connection_pins_v2", null) != null) return null;
            var desired = manifests.desiredManifest();
            if (desired != null && store.setting(PublishedConnections.key(desired), null) == null) freeze(desired);
            store.setSetting("platform_connection_pins_v2", "1");
            return null;
        });
    }
}
