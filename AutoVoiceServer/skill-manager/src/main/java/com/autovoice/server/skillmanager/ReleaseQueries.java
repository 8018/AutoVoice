package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Observe without repairing, saving ACKs or notifying. Keep gateway I/O outside both the command monitor and SQLite snapshots. */
record ReleaseQueries(ReleaseSnapshots snapshots, Supplier<List<String>> instanceIds,
                      Supplier<RuntimeManifestClient.Status> poll, LongSupplier clock) {
    ReleaseObservation observation(ReleaseReadView view) {
        return new ReleaseObservation(view, this::members);
    }

    private List<String> members() {
        return instanceIds.get().stream().sorted().toList();
    }

    private RuntimeManifestClient.Status status() {
        try { return poll.get(); }
        catch (RuntimeException unavailable) { return null; }
    }

    PlatformConfig runtimePlatformConfig() {
        var members = members();
        return snapshots.read(view -> new RuntimePlatformFeed(view).read(members));
    }

    private ReleaseView latest(ReleaseObservation observation, ReleaseView row, List<String> members,
                               RuntimeManifestClient.Status status) {
        var store = observation.store();
        var desired = ManifestCodec.parse(row.manifestJson());
        if (desired == null || row.seq() != desired.releaseSeq() || !row.releaseId().equals(desired.releaseId())
                || !row.contentHash().equals(desired.contentHash()))
            throw SkillPlatformRules.conflict("清单与发布记录不一致");
        if (!"active".equals(row.status()) && new ReleaseCommandEvidence(store).valid(row, desired))
            // Validate durable evidence against its original targets. Runtime drift blocks
            // the feed and promotion, but operators still need the per-target diagnostics.
            observation.transitions().inspectPending(row.seq(), row.targets().stream().map(TargetView::instanceId).toList());
        var health = ReleaseTransitions.health(row, desired, members, status, clock.getAsLong());
        var result = observation.observe(row, members, health);
        if (!result.liveHealth().feedBlocker().isEmpty()
                || !health.anomalies().isEmpty() || status == null || !"pending".equals(status.state())
                || status.instances() == null || status.instances().size() != row.targets().size()
                || status.instances().isEmpty()) return result;
        var build = status.instances().getFirst().buildSha();
        if (build == null || !build.matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) return result;
        boolean revoked = new PublishedConnections(store).revoked(desired);
        if (!"active".equals(row.status()) && (!build.equals(desired.buildSha()) || !revoked
                || !observation.transitions().replaceable(store.activeManifest(), row, desired))) return result;
        if (!revoked && build.equals(desired.buildSha())) return result;
        var expected = revoked ? new ReleaseBuildEvidence(store).recoveryBaseline(desired, build)
                : ReleaseBuildEvidence.onBuild(desired, build, store.promptForManifest(desired, "business"),
                    store.promptForManifest(desired, "chat"));
        String reason = revoked ? "credential_revoked" : "candidate_digest_changed";
        for (var receipt : status.instances()) {
            if (!"pending".equals(receipt.state()) || !reason.equals(receipt.reason())
                    || receipt.snapshotVersion() < 1 || !ReleaseTransitions.matches(expected, receipt)) return result;
        }
        return row.observed(new LiveHealth(health.state(), health.targets(), health.anomalies(), "",
                revoked ? "" : build, revoked ? build : ""));
    }

    // An overlapping command wins. Preserve its durable state and withhold stale live observations
    // (including build offers). No retry loop when the head is changing continuously.
    ReleaseView reconcile(ReleaseObservation observation, ReleaseObservation.Baseline before,
                          ReleaseView row, RuntimeManifestClient.Status polled) {
        var after = observation.baseline(row);
        return latest(observation, row, after.members(), after.equals(before) ? polled : null);
    }

    List<ReleaseView> releases() {
        var before = snapshots.read(view -> observation(view).head());
        if (before == null) return List.of();
        var polled = status();
        return snapshots.read(view -> {
            var rows = view.releases();
            if (rows.isEmpty()) throw SkillPlatformRules.conflict("缺少发布记录");
            var current = reconcile(observation(view), before, rows.getFirst(), polled);
            return rows.stream().map(row -> row.seq() == current.seq() ? current : row).toList();
        });
    }

    ReleaseView release(long seq) {
        record Detail(ReleaseView row, ReleaseObservation.Baseline current) {}
        var detail = snapshots.read(view -> {
            var observation = observation(view);
            var row = observation.required(seq);
            return new Detail(row, seq == view.latestReleaseSeq() ? observation.baseline(row) : null);
        });
        if (detail.current() == null) return detail.row();
        var polled = status();
        return snapshots.read(view -> {
            var observation = observation(view);
            var row = observation.required(seq);
            return seq == view.latestReleaseSeq() ? reconcile(observation, detail.current(), row, polled) : row;
        });
    }
}
