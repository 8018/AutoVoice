package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.web.server.ResponseStatusException;

/** Local validation shared with the coordinator inside its command transaction. */
record ReleaseObservation(ReleaseReadView store, Supplier<List<String>> members) {
    ReleaseEvidence evidence() { return new ReleaseEvidence(store); }
    ReleaseTransitions transitions() { return new ReleaseTransitions(store); }

    private PlatformConfig feed(List<String> members) {
        return new RuntimePlatformFeed(store).read(members);
    }

    boolean publishable(long seq) {
        if (!evidence().current(seq)) return false;
        if (seq == 0) return feed(List.of()) != null;
        var row = store.release(seq);
        return row != null && "active".equals(row.status()) && blocker(row, List.of()).isEmpty();
    }

    private String blocker(ReleaseView row, List<String> members) {
        if (!evidence().current(row.seq())) return "release_history_gap";
        if (!ReleaseEvidence.completeTargets(row)) return "target_evidence_missing";
        var manifest = ManifestCodec.parse(row.manifestJson());
        if (manifest == null) return "invalid_manifest";
        if (!new ReleaseCommandEvidence(store).valid(row, manifest)) return "command_evidence_missing";
        if ("active".equals(row.status()) && !ReleaseEvidence.acknowledged(row, manifest))
            return "ack_evidence_missing";
        if ("active".equals(row.status()) && ReleaseEvidence.promptProjection(store, manifest)
                .entrySet().stream().anyMatch(e -> !e.getValue().equals(store.setting(e.getKey(), null))))
            return "prompt_projection_inconsistent";
        try { return feed(members) == null ? "projection_inconsistent" : ""; }
        catch (ResponseStatusException inconsistent) { return "release_inconsistent"; }
    }

    ReleaseView observe(ReleaseView row, List<String> members, LiveHealth health) {
        return row.observed(new LiveHealth(health.state(), health.targets(), health.anomalies(), blocker(row, members), "", ""));
    }

    // The sequence alone cannot detect activation, an ACK refresh or revocation during the poll.
    record Baseline(ReleaseView row, List<String> members, String desired, String active,
                    PublishedConnections.Version connections, ReleaseWatermark watermark) {}

    Baseline baseline(ReleaseView row) {
        store.requireTransaction();
        return new Baseline(row, members.get(), store.setting("platform_desired_manifest", null),
                store.setting("platform_active_manifest", null),
                new PublishedConnections(store).version(row.seq(), row.releaseId()),
                store.releaseWatermark(row.seq()));
    }

    ReleaseView required(long seq) {
        var row = store.release(seq);
        if (row == null) throw SkillPlatformRules.notFound("发布不存在");
        return row;
    }

    Baseline head() {
        long seq = store.latestReleaseSeq();
        if (seq != 0) return baseline(required(seq));
        if (store.releaseWatermark() != 0) throw SkillPlatformRules.conflict("缺少发布记录");
        return null;
    }
}
