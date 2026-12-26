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
        if (seq == 0) return manifests.activeReleaseSeq() == 0;
        var row = store.release(seq);
        return row != null && "active".equals(row.status()) && blocker(row, List.of()).isEmpty();
    }

    private String blocker(ReleaseView row, List<String> members) {
        if (!evidence.current(row.seq())) return "release_history_gap";
        if (!ReleaseEvidence.completeTargets(row)) return "target_evidence_missing";
        var manifest = manifests.parseManifest(row.manifestJson());
        if (manifest == null) return "invalid_manifest";
        if ("active".equals(row.status()) && !ReleaseEvidence.acknowledged(row, manifest))
            return "ack_evidence_missing";
        try { return feed(members) == null ? "projection_inconsistent" : ""; }
        catch (ResponseStatusException inconsistent) { return "release_inconsistent"; }
    }

    ReleaseView observe(ReleaseView row, List<String> members, LiveHealth health) {
        return row.observed(new LiveHealth(health.state(), health.targets(), health.anomalies(), blocker(row, members)));
    }

    private ReleaseView latest(ReleaseView row, List<String> members, RuntimeManifestClient.Status status) {
        var desired = manifests.parseManifest(row.manifestJson());
        if (desired == null || row.seq() != desired.releaseSeq() || !row.releaseId().equals(desired.releaseId())
                || !row.contentHash().equals(desired.contentHash()))
            throw SkillPlatformRules.conflict("清单与发布记录不一致");
        if (!"active".equals(row.status())) transitions.pending(row.seq(), members);
        var health = ReleaseTransitions.health(row, desired, members, status, clock.getAsLong());
        return observe(row, members, health);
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
