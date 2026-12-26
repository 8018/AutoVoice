package com.autovoice.server.skillmanager;

import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;

/** One database snapshot. Never use the permissive desired-to-active fallback for a runtime pull. */
record RuntimePlatformFeed(SkillPlatformStore store, PlatformManifests manifests, ReleaseProjection projection,
                           ReleaseTransitions transitions) {
    PlatformConfig read(List<String> members) {
        store.legacy().requireTransaction();
        if (!manifests.migrationAllowed()) return null;
        var active = manifests.activeManifest();
        if (active == null || !active.releaseId().equals(store.setting("platform_active_release_id", ""))
                || !Long.toString(active.releaseSeq()).equals(store.setting("platform_active_release_seq", "")))
            return null;
        long latest = store.latestReleaseSeq();
        boolean initial = latest == 0;
        var release = initial ? null : store.release(latest);
        var raw = store.setting("platform_desired_manifest", "");
        var desired = initial && raw.isBlank() ? active : manifests.parseManifest(raw);
        if (initial) {
            if (active.releaseSeq() != 0 || !"initial".equals(active.releaseId()) || !active.equals(desired)
                    || !"0".equals(store.setting("platform_desired_release_seq", "0"))) return null;
        } else if (release == null) {
            return null;
        } else if ("active".equals(release.status())) {
            if (desired == null || !projection.matches(release, desired)
                    || !transitions.activation(release).equals(desired)
                    || release.targets().stream().anyMatch(target ->
                            !"active".equals(target.state()) || target.desiredSeq() != latest
                            || !desired.releaseId().equals(target.desiredReleaseId())
                            || !desired.contentHash().equals(target.desiredHash())
                            || target.ackSeq() != latest || !desired.contentHash().equals(target.ackHash())
                            || !desired.buildSha().equals(target.buildSha()))) return null;
        } else {
            var checked = transitions.pending(latest, members);
            if (!checked.projected() || !checked.manifest().equals(desired))
                throw SkillPlatformRules.conflict("期望清单尚未完成投影");
        }
        String business = manifests.promptForManifest(desired, "business");
        String chat = manifests.promptForManifest(desired, "chat");
        if (!desired.validAllHashes(business, chat)) return null;
        var accepted = new ArrayList<String>();
        if (!initial && release.baseHash() != null && !release.baseHash().isBlank()) accepted.add(release.baseHash());
        if (!accepted.contains(desired.contentHash())) accepted.add(desired.contentHash());
        var revoked = new ArrayList<String>();
        var sourceRevisions = new LinkedHashMap<String, Long>();
        for (var source : desired.sources()) sourceRevisions.put(source.id(), source.revision());
        for (var source : desired.chatSources()) sourceRevisions.put(source.id(), source.revision());
        for (var connection : store.connections()) {
            if (connection.revoked()) revoked.add(connection.id());
            if (!sourceRevisions.containsKey(connection.id())) {
                sourceRevisions.put(connection.id(), (long) connection.revision());
            }
        }
        var toolRevisions = new LinkedHashMap<String, Long>();
        for (var skill : desired.skills()) {
            for (var binding : skill.bindings()) toolRevisions.put(binding.key(), binding.toolRevision());
        }
        return new PlatformConfig(desired.releaseId(), desired.releaseSeq(), desired.contentHash(),
                initial || release.parentSeq() == null || release.parentSeq() == 0 ? ""
                        : store.release(release.parentSeq()).releaseId(),
                accepted, business, chat,
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked, toolRevisions, sourceRevisions);
    }
}
