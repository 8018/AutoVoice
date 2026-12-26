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

    static RuntimeManifest onBuild(RuntimeManifest base, String build, String business, String chat) {
        return RuntimeManifest.create("manager", build, base.snapshotVersion(), 0L, "ok", business, chat,
                base.sources(), base.chatSources(), base.skills(), base.routes(), base.grants(),
                base.capabilities(), base.bindings(), base.searchProvider(), base.policy(), base.model(),
                base.releaseSeq(), base.releaseId());
    }

    // Only the very first publication can have this additional predecessor. Both
    // initial artifacts must be intact and identical except for the attested build.
    void addInitialPredecessors(String baseHash, List<String> accepted) {
        var base = parseManifest(store.setting("platform_initial_alignment", ""));
        if (base == null || !baseHash.equals(base.contentHash()) || !"manager".equals(base.instanceId())) return;
        for (var old : initialWitnesses()) {
            if ("initial".equals(old.releaseId()) && canRefreshInitialBuild(old, base)
                    && !accepted.contains(old.contentHash())) accepted.add(old.contentHash());
        }
    }

    private List<RuntimeManifest> initialWitnesses() {
        try {
            var rows = JSON.readValue(store.setting("platform_initial_witnesses", "[]"), RuntimeManifest[].class);
            return Arrays.stream(rows).filter(Objects::nonNull).filter(RuntimeManifest::intact).toList();
        } catch (IOException | RuntimeException invalid) { return List.of(); }
    }

    RuntimeManifest recoveryBaseline(RuntimeManifest active, String build) {
        var business = promptForManifest(active, "business");
        var chat = promptForManifest(active, "chat");
        var degraded = new PublishedConnections(store).withoutRevoked(active, business, chat);
        return onBuild(degraded, build, business, chat);
    }

    // A revoked receipt keeps historical grants for comparison, but the isolated
    // evaluator must never receive a grant whose tool source no longer exists.
    RuntimeManifest evaluationBaseline(Candidate candidate) {
        var original = manifestForHash(candidate.baseHash());
        if (original == null || !candidate.changes().has("recoveryBuild")) return original;
        if (!canonical(store.revocationWatermarks()).equals(canonical(candidate.dependency().path("revocations"))))
            return null;
        var effective = recoveryBaseline(original, candidate.manifest().buildSha());
        var ids = new HashSet<String>();
        for (var group : List.of(effective.sources(), effective.chatSources()))
            group.forEach(source -> ids.add(source.id()));
        var available = new HashSet<String>();
        var skills = effective.skills().stream()
                .filter(skill -> skill.bindings().stream().allMatch(b -> ids.contains(b.sourceId()))).toList();
        skills.forEach(skill -> available.add(skill.id()));
        return RuntimeManifest.create("manager", effective.buildSha(), effective.snapshotVersion(), 0, "ok",
                promptForManifest(original, "business"), promptForManifest(original, "chat"),
                effective.sources(), effective.chatSources(), skills,
                effective.routes().stream().filter(r -> available.contains(r.skillId())).toList(),
                effective.grants().stream().filter(g -> available.contains(g.skillId())).toList(),
                effective.capabilities(), effective.bindings(), effective.searchProvider(), effective.policy(),
                effective.model(), candidate.baseReleaseSeq(), effective.releaseId());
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
            boolean legacyIdentity = !"manager".equals(active.instanceId()) && installed.intact()
                    && installed.releaseSeq() == 0 && "initial".equals(installed.releaseId())
                    && "ok".equals(installed.lastRefreshStatus()) && active.contentHash().equals(installed.contentHash());
            if ((!legacyIdentity && !canRefreshInitialBuild(active, installed))
                    || new PublishedConnections(store).revoked(active)
                    || store.setting("platform_prompts_by_manifest_" + active.contentHash(), "").isBlank()) return;
            // Keep the publishing identity. A hot gateway may still hold the previous
            // config hash until its next poll, even though it attests the new binary.
            String business = promptForManifest(active, "business");
            String chat = promptForManifest(active, "chat");
            if (!installed.validAllHashes(business, chat)) return;
            var aligned = onBuild(active, installed.buildSha(), business, chat);
            var witnesses = new ArrayList<>(initialWitnesses());
            if (witnesses.stream().noneMatch(m -> m.contentHash().equals(active.contentHash())))
                witnesses.add(active);
            store.setSetting("platform_initial_witnesses", canonical(witnesses));
            store.setSetting("platform_initial_alignment", canonical(aligned));
            storeManifestArtifacts(aligned, business, chat);
            store.setSetting("platform_active_manifest", canonical(aligned));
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
