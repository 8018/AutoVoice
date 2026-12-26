package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.navigation.NavigationCity;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigation.NavigationQuery;
import com.autovoice.server.navigation.PlaceResolver;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.Place;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.places;

/** Convert model arguments to ordered domain stops and bind supplier evidence back to those stops. */
record NavigationProposalAdapter(ResolveBatch resolver) {
    @FunctionalInterface
    interface ResolveBatch {
        String resolve(String arguments, ToolCallTrace trace, boolean multiStop);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Proposal mode never asks a POI supplier to interpret route constraints or user consent. */
    NavigationQueries.Resolution query(String utterance, String arguments, ToolCallTrace trace) {
        try {
            var args = JSON.readTree(arguments);
            var destinations = args.path("destinations");
            var filters = args.path("constraints");
            if (!(args instanceof ObjectNode source) || !destinations.isArray() || args.has("chargingPlan")
                    || (!filters.isMissingNode()
                        && (!filters.isArray() || (!filters.isEmpty() && filters.size() != destinations.size())))) {
                throw new IllegalArgumentException("请确认有序地点和对应条件。");
            }
            var stops = new ArrayList<NavigationQuery.StopQuery>();
            String spoken = utterance == null ? "" : utterance.replaceAll("\\s+", "");
            String city = args.path("city").asText("").strip().replaceFirst("市$", "");
            for (int i = 0; i < destinations.size(); i++) {
                var name = destinations.get(i);
                if (!name.isTextual()) throw new IllegalArgumentException("请提供有效地点。");
                var filter = filters.path(i);
                if (!filter.isMissingNode() && !filter.isObject()) throw new IllegalArgumentException("无效地点条件。");
                String place = name.textValue().strip();
                // Restore a city the model split off a spoken proper name before validating
                // route order (e.g. destination-first “导航去深圳北站，途经东湖公园”).
                if (destinations.size() > 1 && !city.isBlank() && !place.isBlank()
                        && spoken.indexOf(place) == spoken.lastIndexOf(place)
                        && NavigationQueries.savedRef(place) == null) {
                    for (String prefix : List.of(city, city + "市", city + "的", city + "市的")) {
                        if (spoken.contains(prefix + place) && NavigationCity.PREFIX.matcher(prefix + place).matches()) {
                            place = prefix + place;
                            break;
                        }
                    }
                }
                stops.add(new NavigationQuery.StopQuery(place, filter.isEmpty() ? "" : filter.toString()));
            }
            var query = NavigationQuery.interpret(utterance, stops, args.path("routePreviewPreference").asText(null));
            var results = queryPlaces(source, query, trace);
            return new NavigationQueries(results::get).resolve(query);
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException("invalid navigation arguments", error);
        }
    }

    /** Keep one city lookup and one source trace even when a trip contains repeated stops. */
    private Map<NavigationQuery.StopQuery, PlaceResolver.Result> queryPlaces(
            ObjectNode source, NavigationQuery query, ToolCallTrace trace) throws java.io.IOException {
        var batch = source.deepCopy();
        batch.remove(List.of("routePreviewPreference", "constraints"));
        var names = batch.putArray("destinations");
        var filters = JSON.createArrayNode();
        var keys = query.stops().stream().distinct().filter(stop -> {
            if (NavigationQueries.savedRef(stop.name()) == null) return true;
            if (!stop.filterKey().isEmpty()) throw new IllegalArgumentException("无法核验常用地址附加条件。");
            return false;
        }).toList();
        if (keys.isEmpty()) return Map.of();
        for (var stop : keys) {
            names.add(stop.name());
            filters.add(stop.filterKey().isEmpty() ? JSON.createObjectNode() : JSON.readTree(stop.filterKey()));
        }
        if (keys.stream().anyMatch(stop -> !stop.filterKey().isEmpty())) batch.set("constraints", filters);
        var output = JSON.readTree(resolver.resolve(batch.toString(), trace, query.stops().size() > 1));
        if (output.path("blocked").asBoolean()) throw new IllegalArgumentException(output.path("message").asText());
        var resolved = output.path("destinations");
        if (!resolved.isArray() || resolved.size() != keys.size()) {
            throw new IllegalArgumentException("请确认完整的有序地点。");
        }
        var results = new LinkedHashMap<NavigationQuery.StopQuery, PlaceResolver.Result>();
        for (int i = 0; i < keys.size(); i++) {
            var places = new ArrayList<PlaceResolver.Place>();
            for (var poi : resolved.get(i).path("candidates")) {
                if (!poi.path("lat").isNumber() || !poi.path("lon").isNumber()) continue;
                var evidence = new ArrayList<PlaceResolver.Evidence>();
                for (var item : poi.path("conditionEvidence")) {
                    var details = new LinkedHashMap<String, String>();
                    item.fields().forEachRemaining(entry -> details.put(entry.getKey(), entry.getValue().asText()));
                    evidence.add(new PlaceResolver.Evidence(item.path("source").asText(), item.path("field").asText(),
                            item.path("value").asText(), Instant.parse(item.path("retrievedAt").asText()), details));
                }
                places.add(new PlaceResolver.Place(poi.path("poiname").textValue(), poi.get("lat").doubleValue(),
                        poi.get("lon").doubleValue(), "GCJ02", UUID.randomUUID().toString(), evidence));
                if (places.size() == 3) break;
            }
            results.put(keys.get(i), new PlaceResolver.Result(places, null));
        }
        return results;
    }

}
