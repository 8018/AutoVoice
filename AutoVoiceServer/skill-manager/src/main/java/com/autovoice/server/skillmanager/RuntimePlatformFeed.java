package com.autovoice.server.skillmanager;

import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;

/** One database snapshot. Never use the permissive desired-to-active fallback for a runtime pull. */
record RuntimePlatformFeed(SkillPlatformStore store, PlatformManifests manifests, ReleaseEvidence evidence,
                           ReleaseTransitions transitions) {
    PlatformConfig read(List<String> members) {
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
        if (latest == 1) manifests.addInitialPredecessors(release.baseHash(), accepted);
        var revoked = store.revocationWatermarks();
        var fingerprints = new TreeMap<String, String>();
        for (var config : new PublishedConnections(store).read(desired, revoked))
            fingerprints.put(config.id(), config.fingerprint(desired.releaseId()));
        var sourceRevisions = new LinkedHashMap<String, Long>();
        for (var source : desired.sources()) sourceRevisions.put(source.id(), source.revision());
        for (var source : desired.chatSources()) sourceRevisions.put(source.id(), source.revision());
        var toolRevisions = new LinkedHashMap<String, Long>();
        for (var skill : desired.skills()) {
            for (var binding : skill.bindings()) toolRevisions.put(binding.key(), binding.toolRevision());
        }
        return new PlatformConfig(desired.releaseId(), desired.releaseSeq(), desired.contentHash(),
                initial || release.parentSeq() == null || release.parentSeq() == 0 ? ""
                        : store.release(release.parentSeq()).releaseId(),
                accepted, business, chat,
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked.keySet().stream().filter(id -> sourceRevisions.getOrDefault(id, 0L) <= revoked.get(id))
                        .sorted().toList(), toolRevisions, sourceRevisions, revoked, fingerprints);
    }
}
