package com.autovoice.server.navigationcap;

import com.autovoice.server.businesscatalog.NavigationRoutePreview.Preference;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.navigation.NavigationQueries;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.CandidateKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.StreamSupport;

import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidateKeys;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.candidates;
import static com.autovoice.server.navigationcap.NavigationPoiParsingSupport.parseLocation;

import static com.autovoice.server.navigationcap.NavigationToolPayloadMapper.blocked;

/** Validate a request once and coordinate providers in the original stop order. */
record NavigationResolution(NavigationPoiGateway poiGateway, NavigationTrace trace,
        NavigationCandidatePolicy candidates, ChargingInputProvider chargingInputs,
        AttributeInputProvider attributeInputs) {
    private static final Logger LOG = LoggerFactory.getLogger(NavigationResolution.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    String resolve(String argumentsJson, boolean multiStopRequest) {
        try {
            JsonNode args = JSON.readTree(argumentsJson);
            if (args.has("chargingPlan")) return ChargingTripPlanner.resolve(args, chargingInputs);
            JsonNode destinations = args.path("destinations");
            if (!destinations.isArray() || destinations.isEmpty()) {
                throw new IllegalArgumentException("destinations must contain place names");
            }
            if (destinations.size() > 5) {
                return NavigationToolPayloadMapper.tooMany();
            }
            for (JsonNode destination : destinations) {
                if (!destination.isTextual() || destination.asText().isBlank()
                        || destination.asText().length() > 256) {
                    throw new IllegalArgumentException("each destination must be a valid place name");
                }
            }
            JsonNode requestedConstraints = args.path("constraints");
            List<Constraints> constraints = new ArrayList<>();
            try {
                if (!requestedConstraints.isMissingNode() && (!requestedConstraints.isArray()
                        || requestedConstraints.size() != destinations.size())) {
                    return blocked("请分别说明每个地点需要满足的条件。");
                }
                for (int i = 0; i < destinations.size(); i++) {
                    constraints.add(Constraints.parse(requestedConstraints.path(i)));
                }
            } catch (IllegalArgumentException e) {
                return blocked(e.getMessage());
            }
            List<String> unsupported = constraints.stream().flatMap(value -> value.unsupported().stream())
                    .distinct().toList();
            if (!unsupported.isEmpty()) {
                String verified = NavigationAttributePlanner.resolve(args, constraints, attributeInputs);
                if (verified != null) return verified;
                return NavigationToolPayloadMapper.unsupported(unsupported);
            }
            Preference previewPreference = null;
            if (args.has("routePreviewPreference")) {
                try {
                    previewPreference = Preference.valueOf(args.path("routePreviewPreference").asText());
                } catch (IllegalArgumentException e) {
                    return blocked("请说要比较的路线偏好。");
                }
                if (destinations.size() != 1) {
                    return blocked("请先选择一个目的地预览路线。");
                }
            }
            String location = args.path("location").asText("");
            if (parseLocation(location) == null) location = "";
            int limit = Math.max(1, Math.min(3, args.path("limit").asInt(3)));
            boolean multiStop = multiStopRequest || destinations.size() > 1;
            if (multiStop) limit = 3;
            Set<CandidateKey> excluded = candidateKeys(args.path("excluded"));
            var response = new NavigationToolPayloadMapper(previewPreference, multiStop, requestedConstraints,
                    !excluded.isEmpty());
            String currentCity = args.path("locationReferenceCity").asText("").strip();
            boolean cityLookupAttempted = false;
            // When a model repeats a station's city in the global city field, the other
            // stops can still use the device's city. Preserve the shared scope without a fix.
            String scope = args.path("city").asText("").strip();
            boolean scopedStop = multiStop && !scope.isBlank() && (!currentCity.isBlank() || !location.isBlank())
                    && StreamSupport.stream(destinations.spliterator(), false)
                        .anyMatch(stop -> NavigationSearchCriteria.namesCity(stop.asText(), scope));
            for (int i = 0; i < destinations.size(); i++) {
                int stopIndex = i;
                JsonNode destination = destinations.get(i);
                Constraints conditions = constraints.get(i);
                String savedPlace = multiStop ? savedPlace(destination.asText()) : "";
                if (!savedPlace.isBlank() && conditions.active()) {
                    return blocked(NavigationPlaceConstraintService.UNVERIFIED);
                }
                if (!savedPlace.isBlank()) {
                    response.saved(destination.asText(), savedPlace);
                    trace.stop(stopIndex, "saved_place", List.of());
                    continue;
                }
                NavigationSearchCriteria search = NavigationSearchCriteria.parse(
                        destination.asText(), args, conditions, multiStop, scopedStop);
                if (search.city().isBlank()) {
                    if (currentCity.isBlank() && !location.isBlank() && !cityLookupAttempted) {
                        cityLookupAttempted = true;
                        currentCity = poiGateway.reverseGeocodeCity(stopIndex, location);
                    }
                    if (!currentCity.isBlank()) {
                        search = new NavigationSearchCriteria(search.query(), currentCity, search.district(),
                                search.reference(), search.entrance(), currentCity, true);
                    }
                }
                LOG.info("navigation_city_scope stop={} hasFix={} cityScope={}", i, !location.isBlank(),
                        search.city().isBlank() ? "unknown" : search.inferredCity() ? "device" : "specified");
                var result = candidates.select(stopIndex, search, location, limit, excluded, conditions, multiStop);
                response.add(search, conditions, result);
                var matches = result.matches();
                trace.stop(stopIndex,
                        matches.isEmpty() ? conditions.active() ? "conditions_unverified" : "no_candidates" : "resolved",
                        StreamSupport.stream(matches.spliterator(), false)
                                .map(match -> match.path("poiname").asText("")).toList());
            }
            return response.finish();
        } catch (StageGate.Revoked | ToolFailure e) {
            throw e;
        } catch (Exception e) {
            StageGate.Revoked.rethrow(e);
            throw new ToolFailure("resolve_navigation failed: " + e.getMessage(), e);
        }
    }

    private static String savedPlace(String query) {
        return Objects.toString(NavigationQueries.savedRef(query), "");
    }

}
