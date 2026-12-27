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
        return new ReleaseObservation(view, this::members, clock);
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

    List<ReleaseView> releases() {
        var before = snapshots.read(view -> observation(view).head());
        if (before == null) return List.of();
        var polled = status();
        return snapshots.read(view -> {
            var rows = view.releases();
            if (rows.isEmpty()) throw SkillPlatformRules.conflict("缺少发布记录");
            var current = observation(view).reconcile(before, rows.getFirst(), polled);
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
            return seq == view.latestReleaseSeq() ? observation.reconcile(detail.current(), row, polled) : row;
        });
    }
}
