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

    static Map<String, String> promptProjection(PlatformManifests manifests, RuntimeManifest manifest) {
        var settings = new LinkedHashMap<String, String>();
        for (String scope : List.of("business", "chat")) {
            var prompt = manifests.publishedPrompt(manifest, scope);
            settings.put("platform_" + scope + "_prompt", prompt.effective());
            settings.put("platform_" + scope + "_prompt_raw", prompt.raw());
            settings.put("platform_" + scope + "_active_revision", Integer.toString(prompt.revision()));
            settings.put(scope.equals("business") ? "system_prompt" : "chat_system_prompt", prompt.effective());
        }
        settings.put("studio_prompt", "");
        return settings;
    }

    boolean current(long seq) {
        return store.latestReleaseSeq() == seq && store.releaseWatermark() == seq;
    }

    static boolean activationRecorded(ReleaseView release) {
        var events = release.events().stream().filter(e -> "active".equals(e.type())).toList();
        if (events.size() != 1) return false;
        var data = events.getFirst().data();
        return release.contentHash().equals(data.path("contentHash").textValue())
                && release.releaseId().equals(data.path("releaseId").textValue());
    }

    /** Only missing fields and exact predecessor/current values are recoverable, even across torn writes. */
    void requireRepairable(ReleaseView row, RuntimeManifest desired, RuntimeManifest parent) {
        if (!current(row.seq()) || !acknowledged(row, desired) || !activationRecorded(row)) throw conflict();
        for (String kind : List.of("active", "desired")) {
            String prefix = "platform_" + kind + "_";
            String pointer = store.setting(prefix + "release_seq", "");
            if (!pointer.isEmpty() && !pointer.equals(Long.toString(row.seq()))
                    && !pointer.equals(Long.toString(parent.releaseSeq()))) throw conflict();
            String raw = store.setting(prefix + "manifest", "");
            if (raw.isEmpty()) continue;
            var old = manifests.parseManifest(raw);
            if (!desired.equals(old) && !parent.equals(old)) throw conflict();
        }
        String id = store.setting("platform_active_release_id", "");
        if (!id.isEmpty() && !id.equals(row.releaseId()) && !id.equals(parent.releaseId())) throw conflict();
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
                && activationRecorded(release);
    }

    /** The initial release predates the history table. Only its desired projection may be absent. */
    boolean initial(RuntimeManifest active) {
        store.legacy().requireTransaction();
        if (!current(0) || active == null || active.releaseSeq() != 0 || !"initial".equals(active.releaseId())
                || !"initial".equals(store.setting("platform_active_release_id", ""))
                || !"0".equals(store.setting("platform_active_release_seq", ""))
                || !"0".equals(store.setting("platform_desired_release_seq", "0"))) return false;
        String raw = store.setting("platform_desired_manifest", "");
        return raw.isEmpty() || active.equals(manifests.parseManifest(raw));
    }
}
