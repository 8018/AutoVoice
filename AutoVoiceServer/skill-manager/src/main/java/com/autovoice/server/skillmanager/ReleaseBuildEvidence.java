package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;
import java.util.*;

/** Verified build identities for initial alignment, live status and credential replacement. */
record ReleaseBuildEvidence(SkillPlatformStore store, PlatformManifests manifests) {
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

    // At publication #1 a hot gateway may still hold the unbound migration or an older attested build.
    void addInitialPredecessors(String baseHash, List<String> accepted) {
        var base = manifests.parseManifest(store.setting("platform_initial_alignment", ""));
        if (base == null || !baseHash.equals(base.contentHash()) || !"manager".equals(base.instanceId())) return;
        var original = verifiedBootstrap(base);
        if (original != null && !accepted.contains(original)) accepted.add(original);
        for (var old : initialWitnesses()) {
            if ("initial".equals(old.releaseId()) && canRefreshInitialBuild(old, base)
                    && !accepted.contains(old.contentHash())) accepted.add(old.contentHash());
        }
    }

    // The first verified gateway supplies the runtime parameters absent from the
    // migration. Never extend that exception to subsequent binary changes.
    private String verifiedBootstrap(RuntimeManifest base) {
        String hash = store.setting("platform_initial_bootstrap", "");
        if (hash.isBlank() || base.releaseSeq() != 0 || !"initial".equals(base.releaseId())
                || base.snapshotVersion() <= 0 || base.buildSha().isBlank()) return null;
        try {
            var migration = JSON.readValue(store.setting("platform_migration_v1", ""),
                    SkillPlatformModel.MigrationReport.class);
            if (migration == null || !migration.switchAllowed() || !hash.equals(migration.initialManifestHash()))
                return null;
            var old = manifests.parseManifest(store.setting("platform_manifest_by_hash_" + hash, ""));
            return old != null && hash.equals(old.contentHash()) && "manager".equals(old.instanceId())
                    && old.releaseSeq() == 0 && "initial".equals(old.releaseId())
                    && old.snapshotVersion() == 0 && old.buildSha().isEmpty()
                    && "candidate".equals(old.searchProvider()) && old.policy().isEmpty()
                    && old.promptHash().equals(base.promptHash()) && old.chatPromptHash().equals(base.chatPromptHash())
                    && old.catalogHash().equals(base.catalogHash()) ? hash : null;
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    List<RuntimeManifest> initialWitnesses() {
        try {
            var rows = JSON.readValue(store.setting("platform_initial_witnesses", "[]"), RuntimeManifest[].class);
            return Arrays.stream(rows).filter(Objects::nonNull).filter(RuntimeManifest::intact).toList();
        } catch (IOException | RuntimeException invalid) { return List.of(); }
    }

    RuntimeManifest recoveryBaseline(RuntimeManifest active, String build) {
        var business = manifests.promptForManifest(active, "business");
        var chat = manifests.promptForManifest(active, "chat");
        var degraded = new PublishedConnections(store).withoutRevoked(active, business, chat);
        return onBuild(degraded, build, business, chat);
    }
}
