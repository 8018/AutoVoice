package com.autovoice.server.navigation;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/** Trusted provider observations, never free-form model fields or search snippets. */
public final class NavigationAttributeVerifier {
    private NavigationAttributeVerifier() { }
    public enum Truth { TRUE, FALSE, UNKNOWN }
    public enum Kind { OBSERVATION, SCHEDULE }
    public record Query(String destination, String city, String brand, String category, String alias, String feature, boolean openNow) { }
    public record Evidence(String poiId, String field, String condition, Truth truth, Kind kind, String source,
                           Instant observedAt, Instant validUntil, String sourceVersion, String zoneId, boolean synthetic) { }
    public record Place(String id, String name, double latitude, double longitude, String coordinateSystem,
                        String category, String alias, Evidence identity, List<Evidence> attributes) {
        public Place { attributes = List.copyOf(attributes); }
    }
    public record Snapshot(Query query, String version, Set<String> allowedSources, List<Place> places) {
        public Snapshot { allowedSources = Set.copyOf(allowedSources); places = List.copyOf(places); }
    }
    public record Condition(String field, Truth truth, String reason, List<Evidence> evidence) { }
    public record Assessment(Place place, Truth truth, List<Condition> conditions, Instant validUntil, boolean synthetic) { }

    public static List<Assessment> assess(Query query, Snapshot snapshot, Instant now) {
        if (query == null || snapshot == null || now == null || !query.equals(snapshot.query()) || blank(snapshot.version()) ||
                snapshot.places().size() > 20) return List.of();
        var results=new ArrayList<Assessment>();
        for (Place place:snapshot.places()) {
            var conditions=new ArrayList<Condition>();
            boolean duplicate=snapshot.places().stream().filter(p->java.util.Objects.equals(p.id(),place.id())).count()!=1;
            var identity=place.identity();
            if (duplicate || blank(place.id()) || blank(place.name()) || !Double.isFinite(place.latitude()) ||
                    !Double.isFinite(place.longitude()) || Math.abs(place.latitude())>90 || Math.abs(place.longitude())>180 ||
                    !("GCJ02".equals(place.coordinateSystem()) || "WGS84".equals(place.coordinateSystem())) ||
                    !valid(identity,place.id(),snapshot.allowedSources(),now) || !"identity".equals(identity.field()) || identity.truth()!=Truth.TRUE) {
                results.add(new Assessment(place,Truth.UNKNOWN,List.of(new Condition("identity",Truth.UNKNOWN,"identity_unverified",List.of())),null,false));
                continue;
            }
            conditions.add(new Condition("identity",Truth.TRUE,"verified_identity",List.of(identity)));
            if (!blank(query.brand())) conditions.add(staticCondition("brand",normalize(place.name()).contains(normalize(query.brand())),identity));
            if (!blank(query.category())) conditions.add(blank(place.category())?missingStatic("category"):
                staticCondition("category",Arrays.stream(place.category().split(";")).map(NavigationAttributeVerifier::normalize)
                    .anyMatch(normalize(query.category())::equals),identity));
            if (!blank(query.alias())) conditions.add(blank(place.alias())?missingStatic("alias"):
                staticCondition("alias",normalize(place.alias()).equals(normalize(query.alias())),identity));
            if (!blank(query.feature())) conditions.add(observation(place,"feature",query.feature(),snapshot.allowedSources(),now));
            if (query.openNow()) conditions.add(observation(place,"openNow","",snapshot.allowedSources(),now));
            Truth truth=conditions.stream().anyMatch(c->c.truth()==Truth.FALSE)?Truth.FALSE:
                conditions.stream().anyMatch(c->c.truth()==Truth.UNKNOWN)?Truth.UNKNOWN:Truth.TRUE;
            var facts=conditions.stream().flatMap(c->c.evidence().stream()).toList();
            Instant until=truth==Truth.TRUE?facts.stream().map(Evidence::validUntil).min(Instant::compareTo).orElse(null):null;
            results.add(new Assessment(place,truth,List.copyOf(conditions),until,facts.stream().anyMatch(Evidence::synthetic)));
        }
        return List.copyOf(results);
    }
    private static Condition staticCondition(String field,boolean matches,Evidence identity) {
        return new Condition(field,matches?Truth.TRUE:Truth.FALSE,matches?"verified_static_field":"static_field_mismatch",List.of(identity));
    }
    private static Condition missingStatic(String field) { return new Condition(field,Truth.UNKNOWN,"static_field_missing",List.of()); }
    private static Condition observation(Place place,String field,String condition,Set<String> sources,Instant now) {
        var facts=place.attributes().stream().filter(e->field.equals(e.field()) && normalize(condition).equals(normalize(e.condition())) &&
            valid(e,place.id(),sources,now)).toList();
        if (facts.isEmpty()) {
            var reasons=place.attributes().stream().filter(e->field.equals(e.field()) && normalize(condition).equals(normalize(e.condition())))
                .map(e->unverifiedReason(e,place.id(),sources,now)).distinct().sorted().toList();
            return new Condition(field,Truth.UNKNOWN,reasons.isEmpty()?"observation_missing":String.join(",",reasons),List.of());
        }
        var values=facts.stream().map(Evidence::truth).distinct().toList();
        if(values.size()!=1) return new Condition(field,Truth.UNKNOWN,"conflicting_observations",facts);
        Truth truth=values.get(0);
        return new Condition(field,truth,truth==Truth.UNKNOWN?"provider_unknown":"verified_observation",facts);
    }
    private static boolean valid(Evidence e,String poiId,Set<String> sources,Instant now) {
        return e!=null && poiId.equals(e.poiId()) && e.kind()==Kind.OBSERVATION && e.truth()!=null && !blank(e.source()) &&
            sources.contains(e.source()) && !blank(e.sourceVersion()) && e.observedAt()!=null && e.validUntil()!=null &&
            !e.observedAt().isAfter(now) && !e.validUntil().isBefore(now) && !e.validUntil().isBefore(e.observedAt());
    }
    private static String unverifiedReason(Evidence e,String poiId,Set<String> sources,Instant now) {
        if(!poiId.equals(e.poiId()))return "poi_identity_mismatch";
        if(e.kind()!=Kind.OBSERVATION)return "schedule_semantics_unverified";
        if(blank(e.source()) || !sources.contains(e.source()))return "source_untrusted";
        if(blank(e.sourceVersion()))return "source_version_missing";
        if(e.truth()==null)return "value_missing";
        if(e.observedAt()==null || e.validUntil()==null)return "validity_missing";
        if(e.observedAt().isAfter(now))return "future_observation";
        if(e.validUntil().isBefore(e.observedAt()))return "invalid_validity";
        if(e.validUntil().isBefore(now))return "expired_observation";
        return "observation_unverified";
    }
    private static boolean blank(String value) { return value==null || value.isBlank(); }
    private static String normalize(String value) { return value==null?"":value.replaceAll("\\s+","").toLowerCase(Locale.ROOT); }
}
