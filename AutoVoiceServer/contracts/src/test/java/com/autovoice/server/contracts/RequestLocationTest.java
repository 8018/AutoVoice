package com.autovoice.server.contracts;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RequestLocationTest {
    @Test void nearbyAnchorDoesNotRequireReverseGeocodedCityToSearch() {
        var empty = new SessionContext("public", "zh", Map.of());
        var fresh = RequestLocation.replace(empty, Map.of("latitude", 39.9, "longitude", 116.4),
                System.currentTimeMillis());
        String policy = RequestLocation.planningPolicy(fresh);
        assertTrue(policy.contains("直接调用resolve_navigation"), policy);
        assertFalse(policy.contains("城市未知时询问用户"), policy);
        assertNull(RequestLocation.nearbyLocation(RequestLocation.replace(fresh, Map.of(), System.currentTimeMillis())));
    }
    private static final long NOW = 1_800_000_000_000L;
    private static Map<String, Object> fix(long age) {
        return new HashMap<>(Map.of("version", 1, "latitude", 39.9, "longitude", 116.4,
                "coordinateSystem", "WGS84", "capturedAtEpochMs", NOW - age,
                "ageMs", age, "accuracyMeters", 25, "source", "cached"));
    }
    @Test void everyRequestReplacesLocationAndSnapshotIsImmutable() {
        var body = fix(1_000);
        var first = RequestLocation.replace(new SessionContext("s", "zh", Map.of()),
                Map.of("locationContext", body), NOW);
        body.put("latitude", 0);
        assertEquals(39.9, RequestLocation.from(first).latitude());
        var second = RequestLocation.replace(first, Map.of(), NOW);
        assertNull(RequestLocation.from(second));
        assertNull(second.attrs().get("latitude"));
        assertNotNull(RequestLocation.from(first));
    }
    @Test void malformedModernContextCannotFallBackToLegacyOrPriorFix() {
        for (var change : Map.<String, Object>of("ageMs", -1, "latitude", Double.NaN,
                "capturedAtEpochMs", NOW + 1_001, "accuracyMeters", 501,
                "coordinateSystem", "UNKNOWN", "version", 1.5, "source", "invented").entrySet()) {
            var invalid = fix(1_000);
            invalid.put(change.getKey(), change.getValue());
            var context = RequestLocation.replace(new SessionContext("s", "zh", Map.of("latitude", 1)),
                    Map.of("locationContext", invalid, "latitude", 39.9, "longitude", 116.4), NOW);
            assertNull(RequestLocation.from(context), change.getKey());
            assertNull(context.attrs().get("latitude"));
        }
    }
    @Test void subsecondDeviceClockLeadPreservesReportedAgeAndNearbyExpiry() {
        for (long lead : new long[]{1, 340, 1_000}) {
            var fields = fix(0);
            fields.put("capturedAtEpochMs", NOW + lead);
            fields.put("ageMs", 120_000);
            var parsed = RequestLocation.parse(fields, NOW);
            assertNotNull(parsed);
            assertEquals(120_000, parsed.ageAt(NOW));
            assertTrue(parsed.nearbyUsable(NOW));
            assertFalse(parsed.nearbyUsable(NOW + 1));
        }
    }
    @Test void conservativeAgeRejectsStaleAndSeparatesCityFromNearby() {
        assertNull(RequestLocation.parse(fix(86_400_001), NOW));
        var cached = RequestLocation.parse(fix(3_600_000), NOW);
        assertNotNull(cached);
        assertFalse(cached.nearbyUsable(NOW));
        var recent = RequestLocation.parse(fix(120_000), NOW);
        assertTrue(recent.nearbyUsable(NOW));
        assertFalse(recent.nearbyUsable(NOW + 1));
        var falseAge = fix(3_600_000);
        falseAge.put("ageMs", 0);
        assertEquals(3_600_000, RequestLocation.parse(falseAge, NOW).ageMs());
    }
    @Test void legacyFixRemainsSupportedButDoesNotAssertKnownAccuracy() {
        var context = RequestLocation.replace(new SessionContext("s", "zh", Map.of()),
                Map.of("latitude", 39.9, "longitude", 116.4), NOW);
        assertEquals("legacy", RequestLocation.from(context).source());
        assertTrue(RequestLocation.from(context).nearbyUsable(NOW));
        assertNull(RequestLocation.from(context).accuracyMeters());
    }
}
