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
    /** Reconstruct a pre-transaction desired projection only from a complete, current release. */
    void repairDesired(long seq, List<String> targets) {
        store.legacy().requireTransaction();
        var checked = new ReleaseTransitions(store, manifests).inspectPending(seq, targets);
        if (checked.projected()) {
            projectConnections(checked.manifest());
            return;
        }
        var release = checked.release();
        var next = checked.manifest();
        var business = checked.business();
        var chat = checked.chat();
        manifests.storeManifestArtifacts(next, business, chat);
        store.setSetting("platform_desired_manifest", canonical(next));
        store.setSetting("platform_desired_release_seq", Long.toString(seq));
        if ("confirmed".equals(release.status()) && release.confirmedAt() == null)
            store.setReleaseConfirmed(seq, release.createdAt());
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        projectConnections(next);
        store.addReleaseEvent(seq, "desired_repaired", "", "", "", Map.of("contentHash", next.contentHash()));
    }

    void activate(ReleaseView release, RuntimeManifest desired) {
        store.legacy().requireTransaction();
        var verified = new ReleaseTransitions(store, manifests).activation(release);
        if (!verified.equals(desired)) throw SkillPlatformRules.conflict("发布清单已变化");
        if (!"active".equals(release.status()) && new PublishedConnections(store).revoked(desired))
            throw SkillPlatformRules.conflict("连接凭据已撤销，不能激活此发布");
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
        projectConnections(desired);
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

    void projectConnections(RuntimeManifest manifest) {
        var configs = new PublishedConnections(store).read(manifest, store.revocationWatermarks());
        var enabled = new HashSet<String>();
        for (var c : configs) {
            enabled.add(c.id());
            legacy.upsert(new SkillRecord(c.id(), c.name(), c.description(), c.scope(), c.mcpUrl(),
                    c.authHeader(), c.authValue(), c.toolsJson(), true, c.updatedAt(), c.capabilities()));
        }
        for (var row : legacy.findAll(true))
            if (!enabled.contains(row.id())) legacy.disableCredential(row.id());
    }
}
