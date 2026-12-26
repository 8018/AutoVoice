package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;

/** Owns persisted publications and prompt revisions, independently of the admin facade. */
final class PlatformManifests {
    private final SkillPlatformStore store;
    private final RuntimeManifestClient runtime;
    private final SkillManifestCompiler compiler;

    PlatformManifests(SkillPlatformStore store, RuntimeManifestClient runtime, SkillManifestCompiler compiler) {
        this.store = store;
        this.runtime = runtime;
        this.compiler = compiler;
    }

    boolean readOnlyAuthorized() {
        return Boolean.parseBoolean(System.getProperty("autovoice.evaluation.allowReadonly",
                System.getenv().getOrDefault("AUTOVOICE_EVALUATION_ALLOW_READONLY", "false")));
    }

    public boolean migrationAllowed() {
        var report = store.migrationReport();
        return report == null || report.switchAllowed();
    }

    // ---------- manifest artifacts ----------

    RuntimeManifest parseManifest(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            RuntimeManifest manifest = JSON.readValue(json, RuntimeManifest.class);
            return manifest != null && manifest.intact() ? manifest : null;
        } catch (IOException e) { return null; }
    }

    RuntimeManifest activeManifest() {
        return parseManifest(store.setting("platform_active_manifest", ""));
    }

    RuntimeManifest desiredManifest() {
        var desired = parseManifest(store.setting("platform_desired_manifest", ""));
        return desired != null ? desired : activeManifest();
    }

    long activeReleaseSeq() {
        try { return Long.parseLong(store.setting("platform_active_release_seq", "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    RuntimeManifest manifestForHash(String hash) {
        if (hash == null || hash.isBlank()) return null;
        var manifest = parseManifest(store.setting("platform_manifest_by_hash_" + hash, ""));
        if (manifest != null) return manifest;
        var active = activeManifest();
        if (active != null && active.contentHash().equals(hash)) return active;
        var desired = desiredManifest();
        if (desired != null && desired.contentHash().equals(hash)) return desired;
        for (var release : store.releases()) {
            var parsed = parseManifest(release.manifestJson());
            if (parsed != null && parsed.contentHash().equals(hash)) return parsed;
        }
        return null;
    }

    void storeManifestArtifacts(RuntimeManifest manifest, String businessPrompt, String chatPrompt) {
        if (manifest == null) return;
        store.setSetting("platform_manifest_by_hash_" + manifest.contentHash(), canonical(manifest));
        store.setSetting("platform_prompts_by_manifest_" + manifest.contentHash(), canonical(Map.of(
                "business", businessPrompt == null ? "" : businessPrompt,
                "chat", chatPrompt == null ? "" : chatPrompt)));
    }

    String promptForManifest(RuntimeManifest manifest, String scope) {
        String def = "chat".equals(scope) ? SkillManifestCompiler.CHAT_DEFAULT : SkillManifestCompiler.BUSINESS_DEFAULT;
        if (manifest == null) return def;
        String stored = store.setting("platform_prompts_by_manifest_" + manifest.contentHash(), "");
        if (!stored.isBlank()) {
            try {
                var node = JSON.readTree(stored);
                String value = node.path(scope).asText("");
                if (!value.isBlank()) return value;
            } catch (IOException ignored) {}
        }
        String effective = store.setting("platform_" + scope + "_prompt", "");
        if (!effective.isBlank()) return effective;
        return def;
    }

    String rawPrompt(String scope) {
        String raw = store.setting("platform_" + scope + "_prompt_raw", null);
        if (raw != null) return raw;
        int revision = activePromptRevision(scope);
        if (revision > 0) {
            String value = store.promptValue(scope, revision);
            if (value != null) return value;
        }
        return "";
    }

    int activePromptRevision(String scope) {
        String key = "platform_" + scope + "_active_revision";
        try { return Integer.parseInt(store.setting(key, "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    int latestPromptRevision(String scope) {
        var revisions = store.promptRevisions(scope);
        return revisions.isEmpty() ? 0 : ((Number) revisions.getLast().get("revision")).intValue();
    }

    void ensureInitialArtifacts() {
        var active = activeManifest();
        if (active == null) return;
        if (manifestForHash(active.contentHash()) == null) {
            String business = store.setting("platform_business_prompt",
                    store.setting("platform_business_prompt_raw", ""));
            String chat = store.setting("platform_chat_prompt", store.setting("platform_chat_prompt_raw", ""));
            if (business.isBlank()) business = SkillManifestCompiler.BUSINESS_DEFAULT;
            if (chat.isBlank()) chat = SkillManifestCompiler.CHAT_DEFAULT;
            storeManifestArtifacts(active, business, chat);
        }
        if (store.setting("platform_business_prompt_raw", null) == null) {
            store.setSetting("platform_business_prompt_raw", rawPrompt("business"));
        }
        if (store.setting("platform_chat_prompt_raw", null) == null) {
            store.setSetting("platform_chat_prompt_raw", rawPrompt("chat"));
        }
    }

    /**
     * The initial baseline must carry the build and runtime parameters reported by the verified
     * gateway so that candidate manifests are comparable with instance receipts.
     */
    static boolean canRefreshInitialBuild(RuntimeManifest active, RuntimeManifest installed) {
        return active.releaseSeq() == 0 && installed.releaseSeq() == 0
                && "initial".equals(installed.releaseId()) && "ok".equals(installed.lastRefreshStatus())
                && installed.intact() && !Objects.equals(active.buildSha(), installed.buildSha())
                && Objects.equals(active.promptHash(), installed.promptHash())
                && Objects.equals(active.chatPromptHash(), installed.chatPromptHash())
                && Objects.equals(active.catalogHash(), installed.catalogHash())
                && Objects.equals(active.modelHash(), installed.modelHash())
                && Objects.equals(active.policyHash(), installed.policyHash());
    }

    static boolean sameReleaseNewBuild(RuntimeManifest active, RuntimeManifest installed) {
        return active.intact() && installed.intact() && active.releaseSeq() > 0
                && installed.releaseSeq() == active.releaseSeq() && active.releaseId().equals(installed.releaseId())
                && "ok".equals(installed.lastRefreshStatus()) && !active.buildSha().equals(installed.buildSha())
                && active.promptHash().equals(installed.promptHash())
                && active.chatPromptHash().equals(installed.chatPromptHash())
                && active.modelHash().equals(installed.modelHash())
                && active.policyHash().equals(installed.policyHash())
                && active.catalogHash().equals(installed.catalogHash());
    }

    synchronized void alignInitialBaselineBuild() {
        var active = activeManifest();
        if (active == null || active.releaseSeq() > 0 || runtime == null) return;
        if (store.latestReleaseSeq() != 0) return;
        try {
            var installed = runtime.installation();
            if (installed == null || installed.buildSha() == null || installed.buildSha().isBlank()) return;
            store.legacy().transaction(() -> {
                if (!active.equals(activeManifest()) || !new ReleaseEvidence(store, this).initial(active)) return null;
                boolean projected = !store.setting("platform_desired_manifest", "").isEmpty();
                alignVerifiedBuild(active, installed);
                if (projected && !active.equals(activeManifest()))
                    store.setSetting("platform_desired_manifest", canonical(activeManifest()));
                return null;
            });
        } catch (RuntimeException ignored) { /* unverified gateway keeps local baseline */ }
    }

    private void alignVerifiedBuild(RuntimeManifest active, RuntimeManifest installed) {
        if (active.buildSha() != null && !active.buildSha().isBlank() && active.snapshotVersion() > 0) {
            if (!canRefreshInitialBuild(active, installed)) return;
            // Reuse the attested projection. Never compile newer drafts during a binary upgrade.
            String prompts = store.setting("platform_prompts_by_manifest_" + active.contentHash(), "");
            if (prompts.isBlank()) return;
            store.setSetting("platform_manifest_by_hash_" + installed.contentHash(), canonical(installed));
            store.setSetting("platform_prompts_by_manifest_" + installed.contentHash(), prompts);
            store.setSetting("platform_active_manifest", canonical(installed));
            return;
        }
        ObjectNode changes = JSON.createObjectNode();
        changes.put("initial", true);
        var tools = changes.putArray("tools");
        for (var sources : List.of(active.sources(), active.chatSources())) {
            for (var source : sources) {
                for (var tool : source.tools()) {
                    tools.addObject().put("connectionId", source.id()).put("name", tool.name());
                }
            }
        }
        var connections = changes.putArray("connections");
        for (var c : store.connections()) connections.add(c.id());
        changes.putArray("prompts").add("business").add("chat");
        var skills = changes.putArray("skills");
        for (var skill : active.skills()) {
            skills.addObject().put("id", skill.id()).put("revision", skill.revision()).put("action", "update");
        }
        String businessRaw = rawPrompt("business");
        String chatRaw = rawPrompt("chat");
        var compiled = compiler.compile(null, businessRaw, chatRaw, changes, 0, "initial",
                installed.buildSha(), installed.searchProvider(), installed.policy(),
                installed.model(), installed.snapshotVersion());
        if (!compiled.blockers().isEmpty()) return;
        var manifest = compiled.manifest();
        store.setSetting("platform_active_manifest", canonical(manifest));
        store.setSetting("platform_active_release_seq", "0");
        store.setSetting("platform_active_release_id", "initial");
        store.setSetting("platform_business_prompt", compiled.businessPrompt());
        store.setSetting("platform_chat_prompt", compiled.chatPrompt());
        store.setSetting("platform_business_prompt_raw", businessRaw);
        store.setSetting("platform_chat_prompt_raw", chatRaw);
        store.setSetting("platform_manifest_by_hash_" + manifest.contentHash(), canonical(manifest));
        store.setSetting("platform_prompts_by_manifest_" + manifest.contentHash(),
                canonical(Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt())));
        store.setSetting("platform_release_meta_0", canonical(Map.of(
                "prompts", Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt()),
                "candidateHash", manifest.contentHash(), "baselineHash", "",
                "dependencyHash", compiled.dependencyHash())));
    }
}
