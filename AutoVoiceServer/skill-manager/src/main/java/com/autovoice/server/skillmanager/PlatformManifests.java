package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;
import java.util.*;

/** Owns persisted publications and prompt revisions, independently of the admin facade. */
final class PlatformManifests {
    private final SkillPlatformStore store;
    private final RuntimeManifestClient runtime;

    PlatformManifests(SkillPlatformStore store, RuntimeManifestClient runtime) {
        this.store = store;
        this.runtime = runtime;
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

    record Prompt(int revision, String raw, String effective) {}

    // Release identity selects a revision even if a later draft has identical text.
    // Old databases have no per-release pointer. Match history against the manifest,
    // never against the newest draft or the mutable desired projection.
    Prompt publishedPrompt(RuntimeManifest manifest, String scope) {
        String effective = promptForManifest(manifest, scope);
        if (manifest != null) {
            String hash = "chat".equals(scope) ? manifest.chatPromptHash() : manifest.promptHash();
            if (!RuntimeManifest.sha256(effective).equals(hash))
                throw SkillPlatformRules.conflict("提示词与发布清单不一致");
            String pinned = store.setting(promptKey(manifest, scope), "");
            if (!pinned.isEmpty()) {
                try {
                    int revision = Integer.parseInt(pinned);
                    return verifiedPrompt(scope, revision, effective);
                } catch (NumberFormatException e) {
                    throw SkillPlatformRules.conflict("发布提示词版本无效");
                }
            }
        }
        var history = store.promptRevisions(scope);
        String active = store.setting("platform_" + scope + "_active_revision", "");
        Prompt first = null;
        for (var row : history) {
            int revision = ((Number) row.get("revision")).intValue();
            String value = (String) row.get("value");
            if (!effective.equals(expand(scope, value))) continue;
            var match = new Prompt(revision, value, effective);
            if (active.equals(Integer.toString(revision))) return match;
            if (first == null) first = match;
        }
        return first != null ? first : new Prompt(0, effective.equals(expand(scope, "")) ? "" : effective, effective);
    }

    static String promptKey(RuntimeManifest manifest, String scope) {
        return "platform_release_prompt_" + manifest.releaseSeq() + "_" + scope;
    }

    Prompt verifiedPrompt(String scope, int revision, String effective) {
        String raw = revision == 0 ? (effective.equals(expand(scope, "")) ? "" : effective)
                : store.promptValue(scope, revision);
        if (raw == null || !effective.equals(expand(scope, raw)))
            throw SkillPlatformRules.conflict("发布提示词版本与内容不一致");
        return new Prompt(revision, raw, effective);
    }

    private static String expand(String scope, String raw) {
        if (!raw.isBlank()) return raw;
        return "chat".equals(scope) ? SkillManifestCompiler.CHAT_DEFAULT : SkillManifestCompiler.BUSINESS_DEFAULT;
    }

    String rawPrompt(String scope) { return publishedPrompt(activeManifest(), scope).raw(); }

    int activePromptRevision(String scope) { return publishedPrompt(activeManifest(), scope).revision(); }

    int latestPromptRevision(String scope) {
        var revisions = store.promptRevisions(scope);
        return revisions.isEmpty() ? 0 : ((Number) revisions.getLast().get("revision")).intValue();
    }

    void ensureInitialArtifacts() {
        var active = activeManifest();
        if (active == null) return;
        if (store.setting("platform_prompts_by_manifest_" + active.contentHash(), "").isBlank()) {
            String business = store.setting("platform_business_prompt",
                    store.setting("platform_business_prompt_raw", ""));
            String chat = store.setting("platform_chat_prompt", store.setting("platform_chat_prompt_raw", ""));
            if (business.isBlank()) business = SkillManifestCompiler.BUSINESS_DEFAULT;
            if (chat.isBlank()) chat = SkillManifestCompiler.CHAT_DEFAULT;
            if (active.validAllHashes(business, chat)) storeManifestArtifacts(active, business, chat);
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
        // First gateway handshake. Preserve the migrated catalogue and prompt artifacts,
        // even if drafts were saved while the gateway was offline.
        if (installed.releaseSeq() != 0 || !installed.intact() || !"ok".equals(installed.lastRefreshStatus())
                || !(installed.releaseId().isEmpty() || "initial".equals(installed.releaseId()))) return;
        String business = promptForManifest(active, "business");
        String chat = promptForManifest(active, "chat");
        var manifest = RuntimeManifest.create("manager", installed.buildSha(), installed.snapshotVersion(), 0L,
                "ok", business, chat, active.sources(), active.chatSources(), active.skills(), active.routes(),
                active.grants(), active.capabilities(), active.bindings(), installed.searchProvider(),
                installed.policy(), installed.model(), 0, "initial");
        storeManifestArtifacts(manifest, business, chat);
        store.setSetting("platform_active_manifest", canonical(manifest));
    }
}
