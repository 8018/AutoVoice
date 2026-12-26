package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;
import java.util.*;
import java.util.function.LongSupplier;

/** Local projection of a verified release. Caller owns the SQLite transaction. */
record ReleaseProjection(SkillPlatformStore store, PlatformManifests manifests, SqliteSkillStore legacy,
                         LongSupplier clock) {
    boolean matches(ReleaseView release, RuntimeManifest desired) {
        return desired.equals(manifests.activeManifest())
                && desired.equals(manifests.parseManifest(store.setting("platform_desired_manifest", "")))
                && release.seq() == manifests.activeReleaseSeq()
                && release.releaseId().equals(store.setting("platform_active_release_id", ""))
                && Long.toString(release.seq()).equals(store.setting("platform_desired_release_seq", ""))
                && release.events().stream().anyMatch(e -> e.type().equals("active"));
    }

    /** Reconstruct a pre-transaction desired projection only from a complete, current release. */
    void repairDesired(long seq, List<String> targets) {
        store.legacy().requireTransaction();
        var release = store.release(seq);
        if (release == null || store.latestReleaseSeq() != seq || "active".equals(release.status())
                || !manifests.migrationAllowed()) throw inconsistent();
        var next = manifests.parseManifest(release.manifestJson());
        if (next == null || next.releaseSeq() != seq || !release.releaseId().equals(next.releaseId())
                || !release.contentHash().equals(next.contentHash()) || targets.isEmpty()
                || !targets.stream().sorted().toList().equals(release.targets().stream()
                    .map(TargetView::instanceId).sorted().toList())
                || release.targets().stream().anyMatch(t -> t.desiredSeq() != seq
                    || !release.releaseId().equals(t.desiredReleaseId())
                    || !release.contentHash().equals(t.desiredHash()))) throw inconsistent();

        String raw = store.setting("platform_desired_manifest", "");
        var desired = raw.isBlank() ? manifests.activeManifest() : manifests.parseManifest(raw);
        var active = manifests.activeManifest();
        if (desired == null || active == null || active.releaseSeq() != manifests.activeReleaseSeq()
                || active.releaseSeq() >= seq) throw inconsistent();
        String pointer = store.setting("platform_desired_release_seq", "");
        if (next.equals(desired) && Long.toString(seq).equals(pointer)) return;

        long parent = release.parentSeq() == null ? 0 : release.parentSeq();
        var prior = parent == 0 ? active : priorManifest(parent);
        if (parent >= seq || prior.releaseSeq() != parent || !prior.contentHash().equals(release.baseHash())
                || (!desired.equals(next) && !desired.equals(prior))
                || !(pointer.isBlank() || pointer.equals(Long.toString(parent)) || pointer.equals(Long.toString(seq))))
            throw inconsistent();
        if (release.rollbackTargetSeq() == null) {
            if (!active.equals(prior)) throw inconsistent();
        } else {
            var restored = release.rollbackTargetSeq() == 0 ? manifests.manifestForHash(next.contentHash())
                    : priorManifest(release.rollbackTargetSeq());
            if (restored == null || release.rollbackTargetSeq() >= parent
                    || !restored.contentHash().equals(next.contentHash())
                    || !store.release(parent).baseHash().equals(next.contentHash())) throw inconsistent();
        }
        var business = manifests.promptForManifest(next, "business");
        var chat = manifests.promptForManifest(next, "chat");
        if (!next.validAllHashes(business, chat)) throw inconsistent();
        manifests.storeManifestArtifacts(next, business, chat);
        store.setSetting("platform_desired_manifest", canonical(next));
        store.setSetting("platform_desired_release_seq", Long.toString(seq));
        if ("confirmed".equals(release.status()) && release.confirmedAt() == null)
            store.setReleaseConfirmed(seq, release.createdAt());
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        projectConnections();
        store.addReleaseEvent(seq, "desired_repaired", "", "", "", Map.of("contentHash", next.contentHash()));
    }

    private RuntimeManifest priorManifest(long seq) {
        var row = store.release(seq);
        var manifest = row == null ? null : manifests.parseManifest(row.manifestJson());
        if (manifest == null || manifest.releaseSeq() != seq || !manifest.releaseId().equals(row.releaseId())
                || !manifest.contentHash().equals(row.contentHash())) throw inconsistent();
        return manifest;
    }

    private static RuntimeException inconsistent() {
        return SkillPlatformRules.conflict("发布清单、目标实例或基线不一致，请人工核对后再重试");
    }

    void activate(ReleaseView release, RuntimeManifest desired) {
        store.legacy().requireTransaction();
        long seq = release.seq();
        var candidate = store.candidate(release.candidateHash());
        if (candidate != null) {
            for (var change : candidate.changes().path("skills")) {
                String id = change.path("id").asText();
                if (!id.isBlank()) {
                    store.setSkillStatus(id, switch (change.path("action").asText()) {
                        case "disable" -> "disabled";
                        case "delete" -> "deleted";
                        default -> "active";
                    });
                }
            }
        }
        if (!"active".equals(release.status())) store.updateReleaseStatus(seq, "active", clock.getAsLong());
        store.setSetting("platform_active_manifest", canonical(desired));
        store.setSetting("platform_active_release_seq", Long.toString(seq));
        store.setSetting("platform_active_release_id", release.releaseId());
        store.setSetting("platform_desired_manifest", canonical(desired));
        store.setSetting("platform_desired_release_seq", Long.toString(seq));
        applyReleasePrompts(seq, desired);
        projectConnections();
        if (release.events().stream().noneMatch(e -> e.type().equals("active"))) {
            store.addReleaseEvent(seq, "active", "", "", "", Map.of("contentHash", desired.contentHash(),
                    "releaseId", release.releaseId()));
        }
    }

    private void applyReleasePrompts(long seq, RuntimeManifest manifest) {
        String metaJson = store.setting("platform_release_meta_" + seq, "");
        String business = manifests.promptForManifest(manifest, "business");
        String chat = manifests.promptForManifest(manifest, "chat");
        if (!metaJson.isBlank()) {
            try {
                var meta = JSON.readTree(metaJson).path("prompts");
                if (meta.hasNonNull("business")) business = meta.path("business").asText(business);
                if (meta.hasNonNull("chat")) chat = meta.path("chat").asText(chat);
            } catch (IOException ignored) {}
        }
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        // Keep legacy prompt settings in sync for any old read path.
        store.setSetting("system_prompt", business);
        store.setSetting("chat_system_prompt", chat);
        store.setSetting("studio_prompt", "");
    }

    void projectConnections() {
        for (var connection : store.connections()) {
            legacy.upsert(new SkillRecord(connection.id(), connection.name(), connection.description(),
                    connection.scope(), connection.mcpUrl(), connection.authHeader(),
                    connection.revoked() ? "" : connection.authValue(), connection.toolsJson(),
                    connection.enabled() && !connection.revoked(), connection.revision(),
                    connection.capabilities()));
        }
    }
}
