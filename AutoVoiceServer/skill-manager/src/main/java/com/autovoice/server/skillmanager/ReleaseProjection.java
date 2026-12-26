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
