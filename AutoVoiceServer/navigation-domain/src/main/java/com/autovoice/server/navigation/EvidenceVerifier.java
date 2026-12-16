package com.autovoice.server.navigation;

import com.autovoice.server.navigation.NavigationAttributeVerifier.Assessment;
import com.autovoice.server.navigation.ChargingPlanningKernel.Draft;
import com.autovoice.server.navigation.ChargingPlanningKernel.Request;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Compares server-owned observations only. Neither a model nor a device supplies a fresh fact. */
public final class EvidenceVerifier {
    private EvidenceVerifier() {}
    public enum Result { VALID, CHANGED, EXPIRED, UNAVAILABLE }
    public record Attribute(NavigationAttributeVerifier.Snapshot original, String poiId) {}
    public record Charge(Request request, ChargingPlanningKernel.Snapshot original, String optionId) {}

    public static List<Assessment> places(NavigationAttributeVerifier.Snapshot snapshot, Instant now) {
        if (snapshot == null) return List.of();
        return NavigationAttributeVerifier.assess(snapshot.query(), snapshot, now).stream()
                .filter(a -> a.truth() == NavigationAttributeVerifier.Truth.TRUE && !a.synthetic()
                        && a.validUntil() != null && now.isBefore(a.validUntil())).toList();
    }

    public static List<Draft> itineraries(Request request, ChargingPlanningKernel.Snapshot snapshot, Instant now) {
        return ChargingPlanningKernel.plan(request, snapshot, now).drafts().stream()
                .filter(d -> !d.synthetic() && d.validUntil() != null && now.isBefore(d.validUntil()))
                .filter(d -> d.stops().stream().allMatch(s -> s.type() == ChargingPlanningKernel.StopType.REST
                        || s.availability() == ChargingPlanningKernel.Availability.AVAILABLE)).toList();
    }

    private record Source(String field, String source, String version) {}
    private static List<Source> provenance(Assessment assessment) {
        return assessment.conditions().stream().flatMap(c -> c.evidence().stream())
                .map(e -> new Source(e.field(), e.source(), e.sourceVersion())).toList();
    }

    public static Result revalidate(Attribute ref, NavigationAttributeVerifier.Snapshot fresh, Instant now) {
        if (ref == null || ref.original() == null || fresh == null) return Result.UNAVAILABLE;
        var old = ref.original();
        var selected = places(old, now).stream().filter(a -> a.place().id().equals(ref.poiId())).findFirst();
        if (selected.isEmpty()) return Result.EXPIRED;
        if (!old.query().equals(fresh.query()) || !old.version().equals(fresh.version())) return Result.CHANGED;
        var current = places(fresh, now).stream().filter(a -> a.place().id().equals(ref.poiId())).findFirst();
        if (current.isEmpty()) return Result.CHANGED;
        var before = selected.get().place();
        var after = current.get().place();
        return before.name().equals(after.name()) && before.latitude() == after.latitude()
                && before.longitude() == after.longitude() && before.coordinateSystem().equals(after.coordinateSystem())
                && provenance(selected.get()).equals(provenance(current.get())) ? Result.VALID : Result.CHANGED;
    }

    public static Result revalidate(Charge ref, Request request, ChargingPlanningKernel.Snapshot fresh, Instant now) {
        if (ref == null || ref.original() == null || fresh == null || request == null) return Result.UNAVAILABLE;
        if (!Objects.equals(request, ref.request())) return Result.CHANGED;
        var old = ref.original();
        var previous = itineraries(request, old, now).stream().filter(d -> d.optionId().equals(ref.optionId())).toList();
        if (previous.isEmpty()) return Result.EXPIRED;
        var updated = itineraries(request, fresh, now).stream().filter(d -> d.optionId().equals(ref.optionId())).toList();
        if (previous.size() != 1 || updated.size() != 1) return Result.CHANGED;
        var before = previous.getFirst();
        var after = updated.getFirst();
        return before.inputVersion().equals(after.inputVersion()) && before.routeVersion().equals(after.routeVersion())
                && before.vehicleVersion().equals(after.vehicleVersion()) && before.sources().equals(after.sources())
                && old.remainingRoute().value().equals(fresh.remainingRoute().value())
                && before.stops().equals(after.stops()) && before.destination().equals(after.destination())
                && before.energy().equals(after.energy()) ? Result.VALID : Result.CHANGED;
    }
}
