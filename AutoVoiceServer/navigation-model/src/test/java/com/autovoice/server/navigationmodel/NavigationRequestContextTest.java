package com.autovoice.server.navigationmodel;

import com.autovoice.server.navigation.*;

import com.autovoice.server.agentloop.AgentToolCall;
import com.autovoice.server.agentloop.AgentToolResult;

import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class NavigationRequestContextTest {
    private final ObjectMapper json = new ObjectMapper();
    @Test void replacesModelCoordinatesAndPreservesExplicitDestinations() throws Exception {
        var ctx = new SessionContext("s", "zh", Map.of("latitude", 30.65, "longitude", 104.06));
        for (String args : new String[]{"{\"destinations\":[\"北京南站\"]}",
                "{\"destinations\":[\"北京南站\"],\"location\":\"116.4,39.9\"}"}) {
            var result = json.readTree(NavigationRequestContext.bind("resolve_navigation", args, ctx));
            assertEquals("104.06,30.65", result.path("location").asText());
            assertEquals("北京南站", result.path("destinations").get(0).asText());
        }
    }
    @Test void missingAndInvalidDeviceFixCannotBeSuppliedByModel() throws Exception {
        for (var attrs : java.util.List.of(Map.<String,Object>of(),
                Map.<String,Object>of("latitude", 91, "longitude", 104),
                Map.<String,Object>of("latitude", Double.NaN, "longitude", 104))) {
            var ctx = new SessionContext("s", "zh", attrs);
            var result = json.readTree(NavigationRequestContext.bind("resolve_navigation",
                    "{\"destinations\":[\"火车站\"],\"location\":\"116.4,39.9\"}", ctx));
            assertFalse(result.has("location"));
        }
    }
    @Test void unrelatedToolsRemainUntouched() {
        assertEquals("{}", NavigationRequestContext.bind("car_control", "{}", null));
    }
    @Test void bindsOnlyTrustedReferenceCityWithoutOverwritingExplicitCityOrPromotingCachedCoordinates() throws Exception {
        long now = System.currentTimeMillis();
        var location = com.autovoice.server.businesscatalog.context.RequestLocation.parse(Map.of("version", 1,
                "latitude", 31.23, "longitude", 121.47, "coordinateSystem", "GCJ02",
                "capturedAtEpochMs", now - 180_000, "ageMs", 180_000,
                "accuracyMeters", 25, "source", "cached"), now).enriched(31.23, 121.47, "上海市");
        var context = com.autovoice.server.businesscatalog.context.RequestLocation.attach(new SessionContext("s", "zh", Map.of()), location);
        for (String args : new String[]{"{\"destinations\":[\"博物馆\"]}",
                "{\"destinations\":[\"北京博物馆\"],\"city\":\"北京\",\"locationReferenceCity\":\"虚构城市\"}"}) {
            var bound = json.readTree(NavigationRequestContext.bind("resolve_navigation", args, context));
            assertEquals("上海市", bound.path("locationReferenceCity").asText());
            assertFalse(bound.has("location"));
            assertEquals(json.readTree(args).path("city"), bound.path("city"));
        }
        var absent = json.readTree(NavigationRequestContext.bind("resolve_navigation",
                "{\"destinations\":[\"博物馆\"],\"locationReferenceCity\":\"上海市\"}",
                new SessionContext("s", "zh", Map.of())));
        assertFalse(absent.has("locationReferenceCity"));
        var expired = location.enriched(31.23, 121.47, "上海市");
        expired = new com.autovoice.server.businesscatalog.context.RequestLocation(expired.latitude(), expired.longitude(),
                expired.coordinateSystem(), now - 86_400_001, 86_400_001, 25d, "cached", now,
                31.23, 121.47, "上海市");
        assertFalse(json.readTree(NavigationRequestContext.bind("resolve_navigation", "{\"destinations\":[\"博物馆\"]}",
                com.autovoice.server.businesscatalog.context.RequestLocation.attach(context, expired))).has("locationReferenceCity"));
    }
    @Test void modernFreshFixRequiresConversionAndCachedFixNeverBecomesNearby() throws Exception {
        long now = System.currentTimeMillis();
        for (long age : new long[]{1_000, 3_600_000}) {
            var location = com.autovoice.server.businesscatalog.context.RequestLocation.parse(Map.of("version", 1,
                    "latitude", 39.9, "longitude", 116.4, "coordinateSystem", "WGS84",
                    "capturedAtEpochMs", now - age, "ageMs", age, "accuracyMeters", 20, "source", "cached"), now);
            var context = com.autovoice.server.businesscatalog.context.RequestLocation.attach(new SessionContext("s", "zh", Map.of()), location);
            String args = "{\"destinations\":[\"上海博物馆\"],\"city\":\"上海\",\"location\":\"1,1\"}";
            assertFalse(json.readTree(NavigationRequestContext.bind("resolve_navigation", args, context)).has("location"));
            var enriched = com.autovoice.server.businesscatalog.context.RequestLocation.attach(context, location.enriched(39.901, 116.405, "北京市"));
            var result = json.readTree(NavigationRequestContext.bind("resolve_navigation", args, enriched));
            assertEquals(age <= 120_000, result.has("location"));
            if (age <= 120_000) assertEquals("116.405,39.901", result.path("location").asText());
            assertEquals("上海", result.path("city").asText());
        }
    }
}
