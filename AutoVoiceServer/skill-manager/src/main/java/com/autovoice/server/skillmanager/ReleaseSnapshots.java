package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The view never exposes its backing store. A command may also bind it to its own transaction. */
final class ReleaseSnapshots {
    private final SqliteSkillStore legacy;
    private final ReleaseReadView view;

    ReleaseSnapshots(SkillPlatformStore store) {
        legacy = store.legacy();
        view = ReleaseSnapshots.view(store);
    }

    <T> T read(Function<ReleaseReadView, T> reader) {
        return legacy.transaction(() -> reader.apply(view));
    }

    static ReleaseReadView view(SkillPlatformStore store) {
        return new SnapshotView(store);
    }

    private static final class SnapshotView implements ReleaseReadView {
        private final SkillPlatformStore store;
        private final PlatformManifests manifests;

        SnapshotView(SkillPlatformStore store) {
            this.store = store;
            manifests = new PlatformManifests(store, null);
        }

        @Override public void requireTransaction() {
            store.legacy().requireTransaction();
        }
        @Override public ReleaseView release(long seq) {
            return store.release(seq);
        }
        @Override public List<ReleaseView> releases() {
            return store.releases();
        }
        @Override public long latestReleaseSeq() {
            return store.latestReleaseSeq();
        }
        @Override public long releaseWatermark() {
            return store.releaseWatermark();
        }
        @Override public ReleaseWatermark releaseWatermark(long seq) {
            return store.releaseWatermark(seq);
        }
        @Override public String setting(String key, String fallback) {
            return store.setting(key, fallback);
        }
        @Override public Map<String, Long> revocationWatermarks() {
            return store.revocationWatermarks();
        }
        @Override public ConnectionRevision connectionRevision(String id, int revision) {
            return store.connectionRevision(id, revision);
        }
        @Override public boolean migrationAllowed() {
            return manifests.migrationAllowed();
        }
        @Override public RuntimeManifest activeManifest() {
            return manifests.activeManifest();
        }
        @Override public RuntimeManifest manifestForHash(String hash) {
            return manifests.manifestForHash(hash);
        }
        @Override public String promptForManifest(RuntimeManifest manifest, String scope) {
            return manifests.promptForManifest(manifest, scope);
        }
        @Override public PlatformManifests.Prompt publishedPrompt(RuntimeManifest manifest, String scope) {
            return manifests.publishedPrompt(manifest, scope);
        }
    }
}
