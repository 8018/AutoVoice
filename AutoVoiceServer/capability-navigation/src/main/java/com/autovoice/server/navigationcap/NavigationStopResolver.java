package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Candidate;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.CandidateKey;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Place;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.SourceEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.acceptsSourceGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.airportAccessory;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.airportKey;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.arguments;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.fromGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.mergeAirportCandidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.mergePlaces;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.parseLocation;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.places;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.rankAirports;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.validCoordinates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.withinRadius;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.BROAD_AIRPORT_QUERY;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.GENERIC_RAIL_STATION;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.compact;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.isRootAirport;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.shouldSearchAround;

/** Resolves one stop from direct POI results, verified details and geocoding fallbacks. */
record NavigationStopResolver(Map<String, FunctionTool> tools, NavigationSearchPolicy policy,
                              boolean coordinateSearchFallbacks, NavigationPoiGateway poiGateway,
                              NavigationTrace trace, int stopIndex) {
    private static final Logger LOG = LoggerFactory.getLogger(NavigationStopResolver.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    ArrayNode resolve(NavigationSearchCriteria criteria, String location, int limit,
                                 Set<CandidateKey> excluded, Constraints constraints) {
        String query = criteria.query();
        String city = criteria.city();
        boolean referenced = !criteria.reference().isBlank();
        if (city.isBlank() && !referenced && criteria.isGenericLocationQuery()) city = criteria.locationReferenceCity();
        // A trusted reference city scopes fallback search/geocoding, without changing fresh nearby mode.
        boolean cityScoped = (!criteria.inferredCity() && !criteria.city().isBlank()) || !criteria.district().isBlank();
        boolean broadAirportQuery = BROAD_AIRPORT_QUERY.matcher(compact(query)).matches()
                && criteria.entrance().isBlank();
        boolean genericRailStation = GENERIC_RAIL_STATION.matcher(compact(query)).matches();
        if (genericRailStation && !cityScoped && !referenced && !constraints.active()) {
            return toJson(poiGateway.resolveRailStationCandidates(stopIndex, location, city, excluded),
                    limit, excluded, Constraints.NONE);
        }
        int recallLimit = policy.recallLimit();
        boolean nearby = referenced || !cityScoped && shouldSearchAround(query);
        String searchName = nearby && !location.isBlank() && tools.containsKey("maps_around_search")
                ? "maps_around_search" : "maps_text_search";
        if (referenced && !"maps_around_search".equals(searchName)) {
            return JSON.createArrayNode();
        }
        FunctionTool search = tools.get(searchName);
        if (search == null) search = tools.get("maps_text_search");
        if (search == null) throw new ToolFailure("AMap search tool is unavailable");

        Map<String, Object> values = new LinkedHashMap<>();
        String keywords = constraints.keywords(criteria.keywords());
        values.put("keywords", keywords);
        values.put("keyword", keywords);
        values.put("query", keywords);
        values.put("location", cityScoped && !referenced ? "" : location);
        values.put("center", cityScoped && !referenced ? "" : location);
        values.put("city", city);
        values.put("citylimit", !city.isBlank());
        values.put("offset", recallLimit);
        int radius = referenced ? policy.referenceRadiusMeters() : policy.vehicleRadiusMeters();
        double[] center = nearby ? parseLocation(location) : null;
        values.put("radius", radius);
        values.put("sortrule", "distance");
        values.put("limit", recallLimit);
        values.put("page_size", recallLimit);
        values.put("pageSize", recallLimit);
        String raw;
        try {
            raw = poiGateway.queryCall(stopIndex, search.name(), arguments(search, values));
        } catch (ToolFailure primaryError) {
            if (!coordinateSearchFallbacks || referenced || !"maps_around_search".equals(search.name())
                    || !tools.containsKey("maps_text_search")) {
                throw primaryError;
            }
            LOG.warn("AMap around search failed; falling back to text search: {}",
                    primaryError.getMessage());
            search = tools.get("maps_text_search");
            raw = poiGateway.queryCall(stopIndex, search.name(), arguments(search, values));
        }
        List<Candidate> direct = poiGateway.scopedCandidates(stopIndex, raw, recallLimit, search, city);
        List<Place> places = places(raw, recallLimit);

        // 周边搜索适合“附近咖啡店”这类相对目的地，但某些返回只含名称/地址而没有坐标。
        // 先用文本搜索补一次可直接导航的坐标，避免为每个候选消耗 maps_geo 配额。
        if (coordinateSearchFallbacks && direct.isEmpty() && !referenced
                && "maps_around_search".equals(search.name())
                && tools.containsKey("maps_text_search")) {
            FunctionTool textSearch = tools.get("maps_text_search");
            try {
                Map<String, Object> textValues = new LinkedHashMap<>(values);
                String textRaw = poiGateway.queryCall(stopIndex, textSearch.name(), arguments(textSearch, textValues));
                List<Candidate> textCandidates = poiGateway.scopedCandidates(stopIndex, textRaw, recallLimit, textSearch, city);
                direct = textCandidates;
                places = mergePlaces(places(textRaw, recallLimit), places, recallLimit);
            } catch (ToolFailure error) {
                LOG.warn("AMap coordinate enrichment through text search failed; keeping around results: {}",
                        error.getMessage());
            }
        }

        if (broadAirportQuery && !cityScoped && !referenced
                && !location.isBlank() && tools.containsKey("maps_text_search")) {
            String resolvedCity = city.isBlank() ? poiGateway.reverseGeocodeCity(stopIndex, location) : city;
            if (!resolvedCity.isBlank()) {
                city = resolvedCity;
                FunctionTool textSearch = tools.get("maps_text_search");
                Map<String, Object> textValues = new LinkedHashMap<>(values);
                textValues.put("city", resolvedCity);
                textValues.put("citylimit", true);
                try {
                    String textRaw = poiGateway.queryCall(stopIndex, textSearch.name(), arguments(textSearch, textValues));
                    direct = mergeAirportCandidates(direct,
                            poiGateway.scopedCandidates(stopIndex, textRaw, recallLimit, textSearch, city));
                    places = mergePlaces(places(textRaw, recallLimit), places, recallLimit);
                } catch (ToolFailure error) {
                    LOG.warn("AMap citywide airport enrichment failed; keeping nearby results: {}",
                            error.getMessage());
                }
            }
        }
        direct = direct.stream().filter(candidate -> {
            String reason = !validCoordinates(candidate) ? "invalid_coordinates"
                    : constraints.rejectionReason(candidate.name(), candidate.category(), candidate.alias());
            if (reason.isEmpty() && candidate.name().isBlank()) reason = "missing_name";
            if (reason.isEmpty() && !criteria.matches(candidate.name(), candidate.address(),
                    candidate.city(), candidate.district(), candidate.alias())) {
                reason = "place_identity_mismatch";
            }
            if (reason.isEmpty() && !(broadAirportQuery && !referenced || withinRadius(center, candidate, radius))) {
                reason = "outside_radius";
            }
            trace.candidate(stopIndex, "direct", candidate.name(), reason.isEmpty() ? "passed_filter" : reason);
            return reason.isEmpty();
        }).toList();
        if (tools.containsKey("maps_search_detail") && (constraints.active() || !criteria.entrance().isBlank()
                || criteria.isNamedAirport() || criteria.isExactPlace() || criteria.isChargingStation())) {
            long resolvedCount = direct.stream().map(CandidateKey::from)
                    .filter(key -> !excluded.contains(key)).distinct().limit(limit).count();
            int remaining = limit - (int) resolvedCount;
            if (remaining > 0) {
                List<Candidate> enriched = poiGateway.verifiedDetails(stopIndex, places, constraints, criteria,
                        center, radius, remaining, excluded, direct);
                if (!enriched.isEmpty()) {
                    direct = new ArrayList<>(direct);
                    direct.addAll(enriched);
                }
            }
        }
        boolean webBrandGeocoding = constraints.brandOnly()
                && places.stream().anyMatch(Place::hasWebEvidence);
        if (constraints.active() && !webBrandGeocoding) {
            return toJson(broadAirportQuery ? rankAirports(direct, location) : direct, limit, excluded, constraints);
        }
        places = places.stream().filter(place -> {
            boolean match = criteria.matches(place.name(), place.address(), place.city(), place.district())
                    && (!constraints.active() || place.hasWebEvidence() && constraints.matchesBrand(place.name()));
            if (!match) trace.candidate(stopIndex, "place", place.name(), "place_identity_mismatch");
            return match;
        }).toList();
        if (!direct.isEmpty() && !broadAirportQuery) {
            return toJson(direct, limit, excluded, constraints);
        }

        if (broadAirportQuery && !direct.isEmpty()) {
            direct = mergeAirportCandidates(direct, List.of());
            Set<String> resolvedAirports = direct.stream()
                    .filter(candidate -> isRootAirport(candidate.name()))
                    .map(candidate -> airportKey(candidate.name()))
                    .collect(Collectors.toSet());
            places = places.stream()
                    .filter(place -> !resolvedAirports.contains(airportKey(place.name())))
                    .toList();
            if (places.isEmpty()) return toJson(rankAirports(direct, location), limit, excluded, constraints);
        }

        if (places.isEmpty()) {
            if (webBrandGeocoding || !criteria.entrance().isBlank() || nearby || !criteria.district().isBlank()
                    || criteria.isStreetAddress() || criteria.isChargingStation()
                    || criteria.isNamedAirport() || criteria.isExactPlace()) {
                return JSON.createArrayNode();
            }
            places = List.of(new Place(query, query));
        }
        if (broadAirportQuery) {
            places = places.stream()
                    .sorted(Comparator.comparingInt(place -> isRootAirport(place.name()) ? 0 : 1)).toList();
        }
        List<Candidate> geocoded = new ArrayList<>();
        FunctionTool geo = tools.get("maps_geo");
        ToolFailure firstGeoError = null;
        if (geo == null) return toJson(direct, limit, excluded, constraints);
        for (Place place : places) {
            if (broadAirportQuery && airportAccessory(place.name())) continue;
            Map<String, Object> geoValues = new LinkedHashMap<>();
            String placeCity = city.isBlank() ? place.city() : city;
            String address = String.join(" ", placeCity, place.address(), place.name()).trim();
            geoValues.put("address", address);
            geoValues.put("city", placeCity);
            try {
                List<Candidate> points = candidates(
                        poiGateway.callRateLimitedPoiTool(stopIndex, geo, arguments(geo, geoValues)), 1);
                if (!points.isEmpty()) {
                    Candidate point = points.getFirst();
                    if (!poiGateway.cityVerified(stopIndex, point, city, false)
                            || !criteria.acceptsGeocode(point) || !acceptsSourceGeocode(place, point)) {
                        trace.candidate(stopIndex, "geocode", place.name(), "geocode_identity_mismatch");
                        continue;
                    }
                    Candidate candidate = fromGeocode(place, point);
                    String reason = !validCoordinates(candidate) ? "invalid_coordinates"
                            : !(broadAirportQuery && !referenced || withinRadius(center, candidate, radius)) ? "outside_radius"
                            : excluded.contains(CandidateKey.from(candidate)) || geocoded.contains(candidate)
                                ? "excluded_or_duplicate" : "";
                    trace.candidate(stopIndex, "geocode", place.name(), reason.isEmpty() ? "passed_filter" : reason);
                    if (reason.isEmpty()) geocoded.add(candidate);
                } else {
                    trace.candidate(stopIndex, "geocode", place.name(), "missing_coordinates");
                }
            } catch (ToolFailure error) {
                trace.candidate(stopIndex, "geocode", place.name(), "geocode_error");
                if (firstGeoError == null) firstGeoError = error;
                LOG.warn("AMap geocode failed for one candidate; continuing with remaining candidates: {}",
                        error.getMessage());
            }
            if (geocoded.size() >= limit) break;
        }
        if (direct.isEmpty() && geocoded.isEmpty() && firstGeoError != null) throw firstGeoError;
        List<Candidate> result = broadAirportQuery ? mergeAirportCandidates(direct, geocoded) : geocoded;
        return toJson(broadAirportQuery ? rankAirports(result, location) : result, limit, excluded, constraints);
    }

    private ArrayNode toJson(List<Candidate> candidates, int limit, Set<CandidateKey> excluded,
                             Constraints constraints) {
        ArrayNode out = JSON.createArrayNode();
        Set<CandidateKey> seen = new LinkedHashSet<>(excluded);
        for (Candidate candidate : candidates) {
            String reason = out.size() >= limit ? "candidate_limit"
                    : candidate.name().isBlank() ? "missing_name"
                    : !validCoordinates(candidate) ? "invalid_coordinates"
                    : !seen.add(CandidateKey.from(candidate)) ? "excluded_or_duplicate" : "";
            trace.candidate(stopIndex, "final_selection", candidate.name(), reason.isEmpty() ? "selected" : reason);
            if (!reason.isEmpty()) continue;
            ObjectNode item = out.addObject();
            item.put("poiname", candidate.name());
            item.put("lat", candidate.lat());
            item.put("lon", candidate.lon());
            if (!candidate.address().isBlank()) item.put("address", candidate.address());
            if (constraints.active()) {
                if (candidate.source() != null) {
                    SourceEvidence source = candidate.source();
                    constraints.addWebBrandEvidence(item, candidate.name(), source.url(), source.quote(),
                            source.field(), Instant.ofEpochMilli(source.retrievedAt()));
                } else {
                    constraints.addEvidence(item, candidate.name(), candidate.category(), candidate.alias(),
                            candidate.retrievedAt());
                }
            }
        }
        return out;
    }

}
