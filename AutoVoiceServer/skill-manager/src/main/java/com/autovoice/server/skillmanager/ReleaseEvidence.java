package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;

/** Persisted evidence only. Transient runtime observations cannot replace historical receipts. */
record ReleaseEvidence(SkillPlatformStore store, PlatformManifests manifests) {
    private static final Set<String> TARGET_EVENTS = Set.of(
            "targets_bound", "confirmed", "build_confirmed", "recovery_requested");

    static boolean completeTargets(ReleaseView release) {
        var ids = release.targets().stream().map(TargetView::instanceId).sorted().toList();
        if (ids.isEmpty() || ids.stream().anyMatch(String::isBlank) || new HashSet<>(ids).size() != ids.size())
            return false;
        // Earlier deployments persisted the original membership in the command event.
        boolean found = false;
        for (var event : release.events()) {
            if (!TARGET_EVENTS.contains(event.type())) continue;
            var targets = event.data().path("targets");
            if (!targets.isArray() || targets.size() != ids.size()) return false;
            var recorded = new ArrayList<String>();
            for (var member : targets) {
                if (!member.isTextual()) return false;
                recorded.add(member.textValue());
            }
            if (!recorded.stream().sorted().toList().equals(ids)) return false;
            found = true;
        }
        return found;
    }

    static boolean acknowledged(ReleaseView row, RuntimeManifest desired) {
        return completeTargets(row) && row.targets().stream().allMatch(t ->
                "active".equals(t.state()) && t.desiredSeq() == row.seq()
                && desired.releaseId().equals(t.desiredReleaseId()) && desired.contentHash().equals(t.desiredHash())
                && t.observedSeq() == row.seq() && desired.contentHash().equals(t.observedHash())
                && t.ackSeq() == row.seq() && desired.contentHash().equals(t.ackHash())
                && desired.buildSha().equals(t.buildSha()));
    }

    boolean current(long seq) {
        return store.latestReleaseSeq() == seq && store.releaseWatermark() == seq;
    }

    void requireRepairable(ReleaseView row, RuntimeManifest desired) {
        if (!current(row.seq()) || !acknowledged(row, desired)) throw conflict();
        for (String kind : List.of("active", "desired")) {
            String prefix = "platform_" + kind + "_";
            String pointer = store.setting(prefix + "release_seq", "");
            if (!pointer.isBlank() && !pointer.equals(Long.toString(row.seq()))
                    && !pointer.equals(Long.toString(row.parentSeq() == null ? 0 : row.parentSeq()))) throw conflict();
            String raw = store.setting(prefix + "manifest", "");
            if (raw.isBlank()) continue;
            var old = manifests.parseManifest(raw);
            if (old == null || (!old.equals(desired) && !(old.releaseSeq() == row.seq() - 1
                    && old.contentHash().equals(row.baseHash())))) throw conflict();
        }
        String id = store.setting("platform_active_release_id", "");
        var parent = row.seq() == 1 ? null : store.release(row.seq() - 1);
        if (!id.isBlank() && !id.equals(row.releaseId())
                && !id.equals(parent == null ? "initial" : parent.releaseId())) throw conflict();
    }

    private static RuntimeException conflict() {
        return SkillPlatformRules.conflict("发布记录或已确认目标不完整，停止修复");
    }

    boolean matches(ReleaseView release, RuntimeManifest desired) {
        return desired.equals(manifests.activeManifest())
                && desired.equals(manifests.parseManifest(store.setting("platform_desired_manifest", "")))
                && Long.toString(release.seq()).equals(store.setting("platform_active_release_seq", ""))
                && release.releaseId().equals(store.setting("platform_active_release_id", ""))
                && Long.toString(release.seq()).equals(store.setting("platform_desired_release_seq", ""))
                && release.events().stream().anyMatch(e -> e.type().equals("active")
                        && release.contentHash().equals(e.data().path("contentHash").asText())
                        && release.releaseId().equals(e.data().path("releaseId").asText()));
    }
}
