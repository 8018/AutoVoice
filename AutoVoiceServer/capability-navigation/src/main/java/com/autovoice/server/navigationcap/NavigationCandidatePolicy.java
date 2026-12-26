package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.navigationcap.NavigationPlaceConstraintService.Constraints;
import com.autovoice.server.navigationcap.NavigationPoiParsingSupport.CandidateKey;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;

import static com.autovoice.server.navigationcap.NavigationSearchCriteria.transportHub;

/** Resolve a stop, applying reference scope and the transport hub evidence threshold. */
record NavigationCandidatePolicy(Map<String, FunctionTool> tools, NavigationSearchPolicy policy,
        boolean coordinateSearchFallbacks, NavigationPoiGateway poiGateway, NavigationTrace trace,
        HubAccessPoints accessPoints, StageGate stages) {
    private static final ObjectMapper JSON = new ObjectMapper();
    enum Reason { CITY, REFERENCE, HUB, NONE }
    record Result(ArrayNode matches, boolean expanded, Reason reason) {}

    Result select(int stopIndex, NavigationSearchCriteria search, String location, int limit,
                  Set<CandidateKey> excluded, Constraints conditions, boolean multiStop) {
        Reason reason = Reason.NONE;
        boolean expanded = false;
        var resolver = new NavigationStopResolver(tools, policy, coordinateSearchFallbacks, poiGateway,
                trace, stopIndex);
        ArrayNode matches;
        if (search.city().isBlank()) {
            matches = JSON.createArrayNode();
            reason = Reason.CITY;
        } else if (!search.reference().isBlank()) {
            String center = poiGateway.referenceCenter(stopIndex, search);
            if (center.isBlank()) {
                matches = JSON.createArrayNode();
                reason = Reason.REFERENCE;
            } else {
                matches = resolver.resolve(search, center, limit, excluded, conditions);
            }
        } else {
            matches = resolver.resolve(search, location, limit, excluded, conditions);
        }
        if (!multiStop && !conditions.active() && search.entrance().isBlank()
                && search.reference().isBlank() && !matches.isEmpty() && accessPoints != null
                && StreamSupport.stream(matches.spliterator(), false)
                        .allMatch(point -> transportHub(point.path("poiname").asText()))) {
            int hubs = matches.size();
            matches = accessPoints.expand(search.city(), matches, stages);
            expanded = true;
            if (matches.isEmpty() || hubs > 1 && matches.size() == 1) {
                matches.removeAll();
                reason = Reason.HUB;
            }
        }
        return new Result(matches, expanded, reason);
    }
}
