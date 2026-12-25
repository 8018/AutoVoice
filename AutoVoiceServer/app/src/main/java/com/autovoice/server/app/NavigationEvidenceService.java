package com.autovoice.server.app;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.navigation.*;
import com.autovoice.server.navigationmodel.*;
import com.autovoice.server.navigation.EvidenceVerifier.Result;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Trusted, non-model sources for requests which require new observations at selection time. */
final class NavigationEvidenceService {
    interface Review { Result check(List<String> evidenceRefs); }
    record Offer(NavigationQueries.Resolution resolution, Review review) {}
    private final NavigationAttributeSource attributes;
    private final NavigationChargingSource charging;
    private final Clock clock;

    NavigationEvidenceService(NavigationAttributeSource attributes, NavigationChargingSource charging, Clock clock) {
        this.attributes = attributes;
        this.charging = charging;
        this.clock = clock;
    }

    CompletableFuture<Offer> prepare(SessionContext context, String text) {
        if (context.owner().isBlank()) return CompletableFuture.completedFuture(null);
        // Do not retain transport credentials, position or invocation data inside a read-only snapshot.
        var caller = new SessionContext(context.sessionId(), context.language(), Map.of(), context.owner(), "",
                context.createdAtMs(), context.lastActiveAtMs(), context.expiresAtMs());
        boolean attribute = attributes.supports(text);
        boolean charge = charging.supports(text);
        if (attribute == charge) return CompletableFuture.completedFuture(null);
        return attribute
                ? attributes.prepare(context, text).thenApply(snapshot -> places(caller, text, snapshot))
                : charging.prepare(context, text).thenApply(snapshot -> itinerary(caller, text, snapshot));
    }

    private Offer places(SessionContext caller, String text, NavigationAttributeVerifier.Snapshot snapshot) {
        var verified = EvidenceVerifier.places(snapshot, clock.instant());
        if (verified.isEmpty()) return null;
        var choices = new ArrayList<PlaceResolver.Place>();
        var proofs = new HashMap<String, EvidenceVerifier.Attribute>();
        for (var result : verified.stream().limit(3).toList()) {
            var p = result.place();
            var ref = UUID.randomUUID().toString();
            choices.add(new PlaceResolver.Place(p.name(), p.latitude(), p.longitude(), p.coordinateSystem(), ref));
            proofs.put(ref, new EvidenceVerifier.Attribute(snapshot, p.id()));
        }
        var query = NavigationQuery.normalize(text, List.of(snapshot.query().destination()), null);
        var resolution = new NavigationQueries.Resolution(query, List.of(new NavigationQueries.Stop("s1",
                query.stops().getFirst(), new PlaceResolver.Result(choices, null))));
        return new Offer(resolution, ids -> {
            var proof = ids.size() == 1 ? proofs.get(ids.getFirst()) : null;
            if (proof == null) return Result.CHANGED;
            var fresh = attributes.current(caller, snapshot.query()).orTimeout(3, TimeUnit.SECONDS).join();
            return EvidenceVerifier.revalidate(proof, fresh, clock.instant());
        });
    }

    private Offer itinerary(SessionContext caller, String text, NavigationChargingSource.Prepared prepared) {
        if (prepared == null) return null;
        var drafts = EvidenceVerifier.itineraries(prepared.request(), prepared.snapshot(), clock.instant());
        if (drafts.isEmpty()) return null;
        // A proposal presents one complete itinerary for confirmation. Never combine stops from different options.
        var draft = drafts.getFirst();
        var proof = new EvidenceVerifier.Charge(prepared.request(), prepared.snapshot(), draft.optionId());
        var ordered = new ArrayList<ChargingPlanningKernel.Place>();
        draft.stops().forEach(step -> ordered.add(step.place()));
        ordered.add(draft.destination());
        var intent = NavigationQuery.normalize(text, List.of(draft.destination().label()), null);
        var query = new NavigationQuery(intent.purpose(), ordered.stream().map(p ->
                new NavigationQuery.StopQuery(p.label(), "")).toList(), intent.preferences(), intent.requirements());
        var refs = new ArrayList<String>();
        var stops = new ArrayList<NavigationQueries.Stop>();
        for (int i = 0; i < ordered.size(); i++) {
            var p = ordered.get(i);
            var ref = UUID.randomUUID().toString();
            refs.add(ref);
            var selected = new PlaceResolver.Place(p.label(), p.latitude(), p.longitude(), p.coordinateSystem(), ref);
            stops.add(new NavigationQueries.Stop("s" + (i+1), query.stops().get(i),
                    new PlaceResolver.Result(List.of(selected), null)));
        }
        return new Offer(new NavigationQueries.Resolution(query, stops), ids -> {
            if (!refs.equals(ids)) return Result.CHANGED;
            var fresh = charging.current(caller, prepared.request()).orTimeout(3, TimeUnit.SECONDS).join();
            return fresh == null ? Result.UNAVAILABLE
                    : EvidenceVerifier.revalidate(proof, fresh.request(), fresh.snapshot(), clock.instant());
        });
    }
}
