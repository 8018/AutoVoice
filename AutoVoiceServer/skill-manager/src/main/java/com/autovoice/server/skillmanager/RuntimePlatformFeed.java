package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.autovoice.server.skillmcp.SkillConfig;
import java.util.*;

/** One database snapshot. Never use the permissive desired-to-active fallback for a runtime pull. */
record RuntimePlatformFeed(SkillPlatformStore store, PlatformManifests manifests, ReleaseEvidence evidence,
                           ReleaseTransitions transitions) {
    /** Null only for installations which have never had a managed release. */
    static Snapshot verified(SqliteSkillStore legacy, RuntimeManifestClient runtime) {
        legacy.requireTransaction();
        var store = new SkillPlatformStore(legacy);
        if (store.setting("platform_migration_v1", null) == null && store.releaseWatermark() == 0 && store.latestReleaseSeq() == 0
                && store.setting("platform_active_manifest", null) == null
                && store.setting("platform_desired_manifest", null) == null) return null;
        var manifests = new PlatformManifests(store, runtime);
        var feed = new RuntimePlatformFeed(store, manifests, new ReleaseEvidence(store, manifests),
                new ReleaseTransitions(store, manifests));
        var projection = feed.snapshot(runtime == null ? List.of() : runtime.instanceIds());
        if (projection == null) throw SkillPlatformRules.conflict("发布投影不可用");
        return projection;
    }

    record Snapshot(RuntimeManifest manifest, PlatformConfig config, List<SkillConfig> connections) {
        boolean revoked() { return PublishedConnections.revoked(manifest, config.revokedThrough()); }

        List<SkillResponse> enabled() {
            return connections.stream()
                    .map(c -> new SkillResponse(c.id(), c.name(), c.description(), c.scope(), c.mcpUrl(),
                            c.authHeader(), c.authValue(), c.toolsJson(), true, c.updatedAt(), c.capabilities(),
                            c.releaseId())).toList();
        }
    }

    PlatformConfig read(List<String> members) {
        var projection = snapshot(members);
        return projection == null ? null : projection.config();
    }

    private Snapshot snapshot(List<String> members) {
        store.legacy().requireTransaction();
        if (!manifests.migrationAllowed()) return null;
        var active = manifests.activeManifest();
        if (active == null || !active.releaseId().equals(store.setting("platform_active_release_id", ""))
                || !Long.toString(active.releaseSeq()).equals(store.setting("platform_active_release_seq", "")))
            return null;
        long latest = store.latestReleaseSeq();
        if (!evidence.current(latest)) return null;
        boolean initial = latest == 0;
        var release = initial ? null : store.release(latest);
        var desired = initial ? active : manifests.parseManifest(store.setting("platform_desired_manifest", ""));
        if (initial) {
            if (!evidence.initial(active)) return null;
        } else if (release == null) {
            return null;
        } else if ("active".equals(release.status())) {
            if (desired == null || !evidence.matches(release, desired)
                    || !ReleaseEvidence.acknowledged(release, desired)
                    || !transitions.activation(release).equals(desired)) return null;
        } else {
            var checked = transitions.pending(latest, members);
            if (!checked.manifest().equals(desired))
                throw SkillPlatformRules.conflict("期望清单尚未完成投影");
        }
        String business = manifests.promptForManifest(desired, "business");
        String chat = manifests.promptForManifest(desired, "chat");
        if (!desired.validAllHashes(business, chat)) return null;
        var accepted = new ArrayList<String>();
        if (!initial && release.baseHash() != null && !release.baseHash().isBlank()) accepted.add(release.baseHash());
        if (!accepted.contains(desired.contentHash())) accepted.add(desired.contentHash());
        if (latest == 1) new ReleaseBuildEvidence(store, manifests).addInitialPredecessors(release.baseHash(), accepted);
        var revoked = store.revocationWatermarks();
        var fingerprints = new TreeMap<String, String>();
        var connections = new PublishedConnections(store).read(desired, revoked);
        for (var config : connections)
            fingerprints.put(config.id(), config.fingerprint(desired.releaseId()));
        var sourceRevisions = new LinkedHashMap<String, Long>();
        for (var source : desired.sources()) sourceRevisions.put(source.id(), source.revision());
        for (var source : desired.chatSources()) sourceRevisions.put(source.id(), source.revision());
        var toolRevisions = new LinkedHashMap<String, Long>();
        for (var skill : desired.skills()) {
            for (var binding : skill.bindings()) toolRevisions.put(binding.key(), binding.toolRevision());
        }
        return new Snapshot(desired, new PlatformConfig(desired.releaseId(), desired.releaseSeq(), desired.contentHash(),
                initial || release.parentSeq() == null || release.parentSeq() == 0 ? ""
                        : store.release(release.parentSeq()).releaseId(),
                accepted, business, chat,
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked.keySet().stream().filter(id -> sourceRevisions.getOrDefault(id, 0L) <= revoked.get(id))
                        .sorted().toList(), toolRevisions, sourceRevisions, revoked, fingerprints, true), connections);
    }
}
