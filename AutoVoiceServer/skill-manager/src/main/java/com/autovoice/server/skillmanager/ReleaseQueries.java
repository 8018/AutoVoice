package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;
import java.util.function.LongSupplier;
import org.springframework.web.server.ResponseStatusException;

/** Observe without repairing, saving ACKs or notifying. Network I/O precedes the SQLite snapshot. */
record ReleaseQueries(SkillPlatformStore store, PlatformManifests manifests, RuntimeManifestClient runtime,
                      LongSupplier clock, ReleaseEvidence evidence, ReleaseTransitions transitions) {
    private List<String> members() {
        return runtime == null ? List.of() : List.copyOf(runtime.instanceIds());
    }

    private RuntimeManifestClient.Status status() {
        try { return runtime == null ? null : runtime.status(); }
        catch (RuntimeException unavailable) { return null; }
    }

    PlatformConfig runtimePlatformConfig() {
        var members = members();
        return store.legacy().transaction(() -> feed(members));
    }

    PlatformConfig feed(List<String> members) {
        return new RuntimePlatformFeed(store, manifests, evidence, transitions).read(members);
    }

    boolean publishable(long seq) {
        if (!evidence.current(seq)) return false;
        if (seq == 0) return feed(List.of()) != null;
        var row = store.release(seq);
        return row != null && "active".equals(row.status()) && blocker(row, List.of()).isEmpty();
    }

    private String blocker(ReleaseView row, List<String> members) {
        if (!evidence.current(row.seq())) return "release_history_gap";
        if (!ReleaseEvidence.completeTargets(row)) return "target_evidence_missing";
        var manifest = manifests.parseManifest(row.manifestJson());
        if (manifest == null) return "invalid_manifest";
        if (!new ReleaseCommandEvidence(store, manifests).valid(row, manifest)) return "command_evidence_missing";
        if ("active".equals(row.status()) && !ReleaseEvidence.acknowledged(row, manifest))
            return "ack_evidence_missing";
        if ("active".equals(row.status()) && ReleaseEvidence.promptProjection(manifests, manifest)
                .entrySet().stream().anyMatch(e -> !e.getValue().equals(store.setting(e.getKey(), null))))
            return "prompt_projection_inconsistent";
        try { return feed(members) == null ? "projection_inconsistent" : ""; }
        catch (ResponseStatusException inconsistent) { return "release_inconsistent"; }
    }

    ReleaseView observe(ReleaseView row, List<String> members, LiveHealth health) {
        return row.observed(new LiveHealth(health.state(), health.targets(), health.anomalies(), blocker(row, members), "", ""));
    }

    private ReleaseView latest(ReleaseView row, List<String> members, RuntimeManifestClient.Status status) {
        var desired = manifests.parseManifest(row.manifestJson());
        if (desired == null || row.seq() != desired.releaseSeq() || !row.releaseId().equals(desired.releaseId())
                || !row.contentHash().equals(desired.contentHash()))
            throw SkillPlatformRules.conflict("清单与发布记录不一致");
        if (!"active".equals(row.status()) && new ReleaseCommandEvidence(store, manifests).valid(row, desired))
            transitions.inspectPending(row.seq(), members);
        var health = ReleaseTransitions.health(row, desired, members, status, clock.getAsLong());
        var result = observe(row, members, health);
        if (!result.liveHealth().feedBlocker().isEmpty()
                || !health.anomalies().isEmpty() || status == null || !"pending".equals(status.state())
                || status.instances() == null || status.instances().size() != row.targets().size()
                || status.instances().isEmpty()) return result;
        var build = status.instances().getFirst().buildSha();
        if (build == null || !build.matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) return result;
        boolean revoked = new PublishedConnections(store).revoked(desired);
        if (!"active".equals(row.status()) && (!build.equals(desired.buildSha()) || !revoked
                || !transitions.replaceable(manifests.activeManifest(), row, desired))) return result;
        if (!revoked && build.equals(desired.buildSha())) return result;
        var expected = revoked ? new ReleaseBuildEvidence(store, manifests).recoveryBaseline(desired, build)
                : ReleaseBuildEvidence.onBuild(desired, build, manifests.promptForManifest(desired, "business"),
                    manifests.promptForManifest(desired, "chat"));
        String reason = revoked ? "credential_revoked" : "candidate_digest_changed";
        for (var receipt : status.instances()) {
            if (!"pending".equals(receipt.state()) || !reason.equals(receipt.reason())
                    || receipt.snapshotVersion() < 1 || !ReleaseTransitions.matches(expected, receipt)) return result;
        }
        return row.observed(new LiveHealth(health.state(), health.targets(), health.anomalies(), "",
                revoked ? "" : build, revoked ? build : ""));
    }

    List<ReleaseView> releases() {
        synchronized (manifests) {
            var members = members();
            var status = status();
            return store.legacy().transaction(() -> {
                var rows = store.releases();
                if (rows.isEmpty()) {
                    if (store.releaseWatermark() != 0) throw SkillPlatformRules.conflict("缺少发布记录");
                    return List.of();
                }
                var latest = latest(rows.getFirst(), members, status);
                return rows.stream().map(row -> row.seq() == latest.seq() ? latest : row).toList();
            });
        }
    }

    ReleaseView release(long seq) {
        synchronized (manifests) {
            var members = members();
            var status = status();
            return store.legacy().transaction(() -> {
                var row = store.release(seq);
                if (row == null) throw SkillPlatformRules.notFound("发布不存在");
                return seq == store.latestReleaseSeq() ? latest(row, members, status) : row;
            });
        }
    }
}
