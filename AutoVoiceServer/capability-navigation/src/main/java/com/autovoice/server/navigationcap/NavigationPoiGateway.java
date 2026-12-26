package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Candidate;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.CandidateKey;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Place;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.MAX_GENERIC_RAIL_DISTANCE_KM;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.acceptsSourceGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.arguments;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.distanceScore;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.findPoiById;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.firstText;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.firstTextDeep;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.fromGeocode;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.mergePlaces;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.parseEmbeddedJson;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.parseLocation;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.places;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.point;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.usableRail;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.validCoordinates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.withinRadius;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.compact;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.railStationName;
import static com.autovoice.server.navigationcap.NavigationSearchCriteria.sameCity;

/**
 * Rate-limited POI/geocode/detail tool gateway shared across stops in a navigation resolution invocation.
 */
final class NavigationPoiGateway {
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private static final Logger LOG = LoggerFactory.getLogger(NavigationPoiGateway.class);
    // Leave time for the other stops and the gateway response. This bounds scheduling
    // of optional geocodes, not the duration of an upstream call already in flight.
    private static final long RAIL_ENRICHMENT_NANOS = TimeUnit.MILLISECONDS.toNanos(2400);

    record CachedDetail(Candidate candidate, long insertedNanos) { }

    static final class PoiRateGate {
        long next;
        // Only public POI identity/category/coordinates; never live availability or search origins.
        final Map<Place, CachedDetail> details = new LinkedHashMap<>(16, .75f, true);
    }

    private final Map<String, FunctionTool> tools;
    private final ToolCapability.Source caller;
    private final NavigationSearchPolicy policy;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final PoiRateGate poiRateGate;
    private final NavigationTrace trace;
    private final StageGate stages;

    NavigationPoiGateway(Map<String, FunctionTool> tools, ToolCapability.Source caller,
                         NavigationSearchPolicy policy, LongSupplier nanoTime,
                         Sleeper sleeper, PoiRateGate poiRateGate,
                         NavigationTrace trace, StageGate stages) {
        this.tools = tools;
        this.caller = caller;
        this.policy = policy;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
        this.poiRateGate = poiRateGate;
        this.trace = trace;
        this.stages = stages;
    }

    List<Candidate> verifiedDetails(int stopIndex, List<Place> places, Constraints constraints,
                                    NavigationSearchCriteria search, double[] center, int radius, int limit,
                                    Set<CandidateKey> excluded, List<Candidate> direct) {
        Set<CandidateKey> seen = new LinkedHashSet<>(excluded);
        for (Candidate candidate : direct) seen.add(CandidateKey.from(candidate));
        List<Candidate> matches = new ArrayList<>();
        Set<String> queriedIds = new LinkedHashSet<>();
        for (Place place : places) {
            if (queriedIds.size() == policy.detailLimit() || matches.size() == limit) break;
            String skip = place.id().isBlank() ? "missing_poi_id"
                    : !constraints.matchesBrand(place.name()) ? "brand_mismatch"
                    : !search.canEnrich(place) ? "place_identity_mismatch"
                    : !queriedIds.add(place.id()) ? "duplicate" : "";
            if (!skip.isEmpty()) {
                trace.candidate(stopIndex, "detail", place.name(), skip);
                continue;
            }
            try {
                Candidate candidate = poiDetail(stopIndex, place);
                String reason = candidate == null ? "detail_missing_coordinates"
                        : search.needsVerifiedSquareCity(place) && candidate.city().isBlank() ? "missing_verified_city"
                        : !cityVerified(stopIndex, candidate, search.city(), false) ? "city_unverified"
                        : !withinRadius(center, candidate, radius) ? "outside_radius"
                        : constraints.rejectionReason(candidate.name(), candidate.category(), candidate.alias());
                if (reason.isEmpty() && !search.matches(candidate.name(), candidate.address(),
                        candidate.city(), candidate.district(), candidate.alias())) {
                    reason = "place_identity_mismatch";
                }
                if (reason.isEmpty() && !seen.add(CandidateKey.from(candidate))) {
                    reason = "excluded_or_duplicate";
                }
                trace.candidate(stopIndex, "detail", place.name(), reason.isEmpty() ? "passed_filter" : reason);
                if (reason.isEmpty()) matches.add(candidate);
            } catch (ToolFailure error) {
                trace.candidate(stopIndex, "detail", place.name(), "detail_error");
                if (Thread.currentThread().isInterrupted()) throw error;
                LOG.warn("AMap place detail could not be verified: {}", error.getClass().getSimpleName());
            }
        }
        return matches;
    }

    Candidate poiDetail(int stopIndex, Place place) {
        synchronized (poiRateGate) {
            CachedDetail hit = poiRateGate.details.get(place);
            if (hit != null) {
                long age = nanoTime.getAsLong() - hit.insertedNanos();
                if (age >= 0 && age < TimeUnit.MINUTES.toNanos(5)) {
                    trace.candidate(stopIndex, "detail_cache", place.name(), "hit");
                    return hit.candidate();
                }
                poiRateGate.details.remove(place);
            }
        }
        // The upstream call is outside the cache lock. A failed or mismatched result is not cached.
        FunctionTool detail = tools.get("maps_search_detail");
        JsonNode raw = parseEmbeddedJson(callRateLimitedPoiTool(stopIndex, detail,
                arguments(detail, Map.of("id", place.id()))));
        JsonNode poi = findPoiById(raw, place.id());
        if (poi == null) return null;
        double[] coordinates = point(poi);
        if (coordinates == null) return null;
        String name = firstText(poi, "name");
        String address = firstText(poi, "address");
        String city = firstText(poi, "city", "cityname");
        String district = firstText(poi, "adname", "district");
        Candidate candidate = new Candidate(name.isBlank() ? place.name() : name, coordinates[1], coordinates[0],
                address.isBlank() ? place.address() : address,
                city.isBlank() ? place.city() : city,
                district.isBlank() ? place.district() : district,
                firstText(poi, "type"), firstText(poi, "alias"), Instant.now());
        if (!validCoordinates(candidate)) return null;
        synchronized (poiRateGate) {
            poiRateGate.details.put(place, new CachedDetail(candidate, nanoTime.getAsLong()));
            while (poiRateGate.details.size() > 128) {
                poiRateGate.details.remove(poiRateGate.details.keySet().iterator().next());
            }
        }
        return candidate;
    }

    /**
     * 地理编码和地点详情请求共用整个 Skill 会话的节流门。只有高德明确
     * 返回 QPS 超限时才在本请求内退避一次，网络错误和业务错误仍立即失败。
     */
    String queryCall(int stopIndex, String tool, String args) {
        long started = System.nanoTime();
        String outcome = "error";
        int count = -1;
        List<String> names = List.of();
        try {
            stages.start();
            String result = caller.call(tool, args, stages);
            stages.start();
            outcome = "ok";
            try {
                if (!tool.equals("maps_regeocode")) {
                    names = tool.equals("maps_geo")
                            ? candidates(result, policy.railLimit()).stream().map(Candidate::name).toList()
                            : places(result, policy.railLimit()).stream().map(Place::name).toList();
                    count = names.size();
                }
            } catch (RuntimeException ignored) { }
            return result;
        } catch (ToolFailure error) {
            StageGate.Revoked.rethrow(error);
            stages.start();
            if (isQpsExceeded(error)) outcome = "qps_error";
            else if (Thread.currentThread().isInterrupted()) outcome = "cancelled";
            throw error;
        } catch (RuntimeException error) {
            StageGate.Revoked.rethrow(error);
            throw error;
        } finally {
            trace.query(stopIndex, tool, args, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    outcome, count, names);
        }
    }

    String callRateLimitedPoiTool(int stopIndex, FunctionTool tool, String argumentsJson) {
        return callRateLimitedPoiTool(stopIndex, tool, argumentsJson, null);
    }

    String callRateLimitedPoiTool(int stopIndex, FunctionTool tool, String argumentsJson, Long deadline) {
        for (int attempt = 0; attempt < 2; attempt++) {
            long waitStarted = System.nanoTime();
            try {
                if (!awaitPoiSlot(deadline)) return null;
            } finally {
                trace.waitTime(stopIndex, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted));
            }
            try {
                return queryCall(stopIndex, tool.name(), argumentsJson);
            } catch (ToolFailure error) {
                if (attempt > 0 || !isQpsExceeded(error)) throw error;
                deferPoiCalls(TimeUnit.MILLISECONDS.toNanos(policy.backoffMs()));
                LOG.warn("AMap POI tool QPS exceeded; retrying once after backoff");
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private boolean awaitPoiSlot(Long deadline) {
        long waitNanos;
        synchronized (poiRateGate) {
            long now = nanoTime.getAsLong();
            waitNanos = Math.max(0, poiRateGate.next - now);
            // A skipped optional read must not reserve a slot ahead of the next turn.
            if (deadline != null && now + waitNanos - deadline >= 0) return false;
            poiRateGate.next = Math.max(now, poiRateGate.next)
                    + TimeUnit.MILLISECONDS.toNanos(policy.minimumIntervalMs());
        }
        sleepNanos(waitNanos);
        return deadline == null || nanoTime.getAsLong() - deadline < 0;
    }

    private void deferPoiCalls(long delayNanos) {
        synchronized (poiRateGate) {
            poiRateGate.next = Math.max(poiRateGate.next, nanoTime.getAsLong() + delayNanos);
        }
    }

    private void sleepNanos(long nanos) {
        if (nanos <= 0) return;
        try {
            sleeper.sleep(Math.max(1, TimeUnit.NANOSECONDS.toMillis(nanos)));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            stages.start();
            throw new ToolFailure("AMap POI tool rate-limit wait interrupted", error);
        }
    }

    private static boolean isQpsExceeded(ToolFailure error) {
        String message = error.getMessage();
        return message != null && (message.contains("CUQPS_HAS_EXCEEDED_THE_LIMIT")
                || message.contains("QPS_HAS_EXCEEDED_THE_LIMIT"));
    }

    String reverseGeocodeCity(int stopIndex, String location) {
        FunctionTool regeocode = tools.get("maps_regeocode");
        if (regeocode == null) return "";
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("location", location);
        try {
            JsonNode parsed = parseEmbeddedJson(
                    queryCall(stopIndex, regeocode.name(), arguments(regeocode, values)));
            String city = firstTextDeep(parsed, "city");
            if (!city.isBlank()) return city;
            // AMap returns city:[] for municipalities; province then names the city.
            String province = firstTextDeep(parsed, "province");
            return Set.of("北京市", "上海市", "天津市", "重庆市").contains(province) ? province : "";
        } catch (ToolFailure ignored) {
            return "";
        }
    }

    List<Candidate> scopedCandidates(int stopIndex, String raw, int limit, FunctionTool tool, String city) {
        JsonNode properties = parseEmbeddedJson(tool.parametersJson()).path("properties");
        boolean strict = "maps_text_search".equals(tool.name())
                && properties.has("city") && properties.has("citylimit");
        return candidates(raw, limit).stream()
                .filter(point -> cityVerified(stopIndex, point, city, strict))
                .toList();
    }

    boolean cityVerified(int stopIndex, Candidate point, String city, boolean strictTextSearch) {
        if (!validCoordinates(point) || city.isBlank()) return false;
        String actual = point.city();
        if (actual.isBlank()) {
            if (strictTextSearch) return true;
            actual = reverseGeocodeCity(stopIndex, point.lon() + "," + point.lat());
        }
        return !actual.isBlank() && sameCity(city, actual);
    }

    String referenceCenter(int stopIndex, NavigationSearchCriteria criteria) {
        FunctionTool search = tools.get("maps_text_search");
        if (search == null) return "";
        String city = criteria.city();
        String keywords = (criteria.district() + " " + criteria.reference()).strip();
        Map<String, Object> values = Map.of("keywords", keywords, "keyword", keywords,
                "query", keywords, "city", city, "citylimit", !city.isBlank(),
                "limit", policy.recallLimit(), "offset", policy.recallLimit());
        String raw = queryCall(stopIndex, search.name(), arguments(search, values));
        var exact = scopedCandidates(stopIndex, raw, policy.recallLimit(), search, city).stream()
                .filter(NavigationPoiParsingSupport::validCoordinates)
                .filter(candidate -> criteria.matchesReference(candidate.name(), candidate.address()))
                .filter(candidate -> criteria.matchesArea(candidate.name(), candidate.address(),
                        candidate.city(), candidate.district()))
                .map(candidate -> candidate.lon() + "," + candidate.lat()).distinct().toList();
        var landmarks = places(raw, policy.recallLimit()).stream()
                .filter(place -> criteria.matchesReference(place.name(), place.address()))
                .filter(place -> criteria.matchesArea(place.name(), place.address(), place.city(), place.district()))
                .toList();
        if (exact.size() > 1 || landmarks.size() > 1) return "";
        if (exact.size() == 1) return exact.getFirst();
        if (landmarks.size() != 1) return "";

        Place place = landmarks.getFirst();
        if (!place.id().isBlank() && tools.containsKey("maps_search_detail")) {
            try {
                Candidate detail = poiDetail(stopIndex, place);
                if (detail != null && cityVerified(stopIndex, detail, city, false)
                        && criteria.matchesReference(detail.name(), detail.address())
                        && criteria.matchesArea(detail.name(), detail.address(), detail.city(), detail.district())) {
                    return detail.lon() + "," + detail.lat();
                }
            } catch (ToolFailure error) {
                if (Thread.currentThread().isInterrupted()) throw error;
                LOG.warn("AMap reference detail could not be verified: {}", error.getClass().getSimpleName());
            }
        }
        if (!tools.containsKey("maps_geo")) return "";
        String placeCity = city.isBlank() ? place.city() : city;
        if (placeCity.isBlank() && place.address().isBlank()) return "";
        FunctionTool geo = tools.get("maps_geo");
        var point = candidates(callRateLimitedPoiTool(stopIndex, geo, arguments(geo, Map.of("city", placeCity,
                        "address", String.join(" ", placeCity, place.address(), place.name()).trim()))), 2)
                .stream().filter(candidate -> cityVerified(stopIndex, candidate, city, false))
                .filter(candidate -> criteria.matchesArea(place.name(), place.address(),
                        candidate.city(), candidate.district()))
                .filter(candidate -> acceptsSourceGeocode(place, candidate))
                .filter(candidate -> compact(candidate.address()).contains(compact(place.name()))
                        || !place.address().isBlank()
                        && compact(candidate.address()).contains(compact(place.address())))
                .map(candidate -> candidate.lon() + "," + candidate.lat()).distinct().toList();
        return point.size() == 1 ? point.getFirst() : "";
    }

    /** Resolve current city before any category search; never use an unbounded national fallback. */
    List<Candidate> resolveRailStationCandidates(int stopIndex, String location, String city,
                                                 Set<CandidateKey> excluded) {
        double[] origin = parseLocation(location);
        if (origin == null) return List.of();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("keywords", "火车站");
        values.put("keyword", "火车站");
        values.put("query", "火车站");
        values.put("types", "150200");
        values.put("location", location);
        values.put("center", location);
        values.put("city", city);
        values.put("citylimit", true);
        values.put("radius", 50_000);
        values.put("sortrule", "distance");
        values.put("special", false);
        values.put("offset", policy.railLimit());
        values.put("limit", policy.railLimit());
        values.put("page_size", policy.railLimit());
        values.put("pageSize", policy.railLimit());

        List<Candidate> direct = new ArrayList<>();
        List<Place> unresolved = new ArrayList<>();
        FunctionTool around = tools.get("maps_around_search");
        if (around != null) {
            try {
                String raw = queryCall(stopIndex, around.name(), arguments(around, values));
                direct.addAll(scopedCandidates(stopIndex, raw, policy.railLimit(), around, city));
                unresolved.addAll(places(raw, policy.railLimit()));
            } catch (ToolFailure error) {
                LOG.warn("Rail nearby search failed; trying current-city search: {}", error.getMessage());
            }
        }
        if (nearbyRailCandidates(stopIndex, direct, origin).isEmpty() && !city.isBlank()
                && tools.containsKey("maps_text_search")) {
            FunctionTool search = tools.get("maps_text_search");
            try {
                String raw = queryCall(stopIndex, search.name(), arguments(search, values));
                direct.addAll(scopedCandidates(stopIndex, raw, policy.railLimit(), search, city));
                unresolved = mergePlaces(unresolved, places(raw, policy.railLimit()), policy.railLimit());
            } catch (ToolFailure error) {
                LOG.warn("Rail current-city search failed: {}", error.getMessage());
            }
        }
        if (!city.isBlank() && tools.containsKey("maps_geo")) {
            Set<String> known = direct.stream().map(Candidate::name).collect(Collectors.toSet());
            long deadline = nanoTime.getAsLong() + RAIL_ENRICHMENT_NANOS;
            var usable = new LinkedHashSet<CandidateKey>();
            for (Candidate point : direct) {
                if (usableRail(point, origin)) usable.add(CandidateKey.from(point));
            }
            usable.removeAll(excluded);
            int attempts = 0;
            for (Place place : unresolved) {
                if (usable.size() >= 3 || attempts >= policy.detailLimit()
                        || nanoTime.getAsLong() - deadline >= 0 || Thread.currentThread().isInterrupted()) break;
                if (!place.city().isBlank() && !sameCity(city, place.city())) continue;
                if (!railStationName(place.name()) || known.contains(place.name())) {
                    trace.candidate(stopIndex, "rail_geocode", place.name(),
                            !railStationName(place.name()) ? "not_rail_station" : "already_has_coordinates");
                    continue;
                }
                Map<String, Object> geoValues = Map.of("city", city,
                        "address", String.join(" ", city, place.address(), place.name()).trim());
                try {
                    attempts++;
                    String response = callRateLimitedPoiTool(stopIndex, tools.get("maps_geo"),
                            arguments(tools.get("maps_geo"), geoValues), deadline);
                    if (response == null) break;
                    List<Candidate> points = candidates(response, 1);
                    if (!points.isEmpty()) {
                        Candidate point = points.getFirst();
                        if (!cityVerified(stopIndex, point, city, false)
                                || !acceptsSourceGeocode(place, point)) {
                            trace.candidate(stopIndex, "rail_geocode", place.name(), "geocode_identity_mismatch");
                            continue;
                        }
                        Candidate station = fromGeocode(place, point);
                        direct.add(station);
                        var key = CandidateKey.from(station);
                        if (usableRail(station, origin) && !excluded.contains(key)) usable.add(key);
                        trace.candidate(stopIndex, "rail_geocode", place.name(), "coordinates_enriched");
                    } else {
                        trace.candidate(stopIndex, "rail_geocode", place.name(), "missing_coordinates");
                    }
                } catch (ToolFailure error) {
                    trace.candidate(stopIndex, "rail_geocode", place.name(), "geocode_error");
                    LOG.warn("Rail coordinate enrichment failed: {}", error.getMessage());
                }
            }
        }
        return nearbyRailCandidates(stopIndex, direct, origin);
    }

    private List<Candidate> nearbyRailCandidates(int stopIndex, List<Candidate> candidates, double[] origin) {
        if (origin == null) return List.of();
        Set<Candidate> seen = new LinkedHashSet<>();
        return candidates.stream()
                .filter(point -> {
                    String reason = !railStationName(point.name()) ? "not_rail_station"
                            : !seen.add(point) ? "duplicate"
                            : !validCoordinates(point) ? "invalid_coordinates"
                            : !withinRadius(origin, point, (int) (MAX_GENERIC_RAIL_DISTANCE_KM * 1000))
                                ? "outside_radius" : "";
                    trace.candidate(stopIndex, "rail_filter", point.name(),
                            reason.isEmpty() ? "passed_filter" : reason);
                    return reason.isEmpty();
                })
                .sorted(Comparator.comparingDouble(point -> distanceScore(origin, point)))
                .toList();
    }
}
