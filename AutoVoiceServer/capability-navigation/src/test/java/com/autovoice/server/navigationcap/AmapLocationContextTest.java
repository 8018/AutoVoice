package com.autovoice.server.navigationcap;

import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.StageGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AmapLocationContextTest {
    private final ObjectMapper json = new ObjectMapper();
    private RequestLocation enrich(AmapRoutePreview service, RequestLocation location) {
        return service.enrichLocation(location, System.nanoTime() + 2_500_000_000L, "test", StageGate.OPEN);
    }

    private RequestLocation fix(String crs) {
        long now = System.currentTimeMillis();
        return RequestLocation.parse(Map.of("version", 1, "latitude", 39.907291,
                "longitude", 116.391317, "coordinateSystem", crs, "capturedAtEpochMs", now - 3_600_000,
                "ageMs", 3_600_000, "accuracyMeters", 25, "source", "cached"), now);
    }
    @Test void convertsBeforeReverseGeocodingAndMemoizesExactFixWithoutRefreshingAge() {
        AtomicInteger calls = new AtomicInteger();
        var service = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {
            if (calls.incrementAndGet() == 1) {
                assertEquals("/v3/assistant/coordinate/convert", path);
                return json.readTree("{\"status\":\"1\",\"locations\":\"116.397499,39.908722\"}");
            }
            assertEquals("/v3/geocode/regeo", path);
            assertEquals("116.397499,39.908722", params.get("location"));
            return json.readTree("{\"status\":\"1\",\"regeocode\":{\"addressComponent\":{\"city\":[],\"province\":\"北京市\"}}}");
        });
        var original = fix("WGS84");
        var enriched = enrich(service, original);
        assertEquals("北京市", enriched.city());
        assertEquals(39.908722, enriched.amapLatitude());
        assertEquals(original.ageMs(), enriched.ageMs());
        assertFalse(enriched.nearbyUsable(System.currentTimeMillis()));
        assertEquals(enriched, enrich(service, original));
        assertEquals(2, calls.get());
    }
    @Test void conversionFailureNeverUsesWgs84AsAmapPositionOrInventsCity() {
        var service = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {
            assertEquals("/v3/assistant/coordinate/convert", path);
            return json.readTree("{\"status\":\"0\"}");
        });
        var result = enrich(service, fix("WGS84"));
        assertNull(result.city());
        assertNull(result.amapLatitude());
    }
    @Test void geocodingFailureAndNonMunicipalityProvinceLeaveCityUnknown() {
        for (String reply : new String[]{"{\"status\":\"0\"}",
                "{\"status\":\"1\",\"regeocode\":{\"addressComponent\":{\"city\":[],\"province\":\"四川省\"}}}"}) {
            var service = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> json.readTree(reply));
            assertNull(enrich(service, fix("GCJ02")).city());
        }
    }
    @Test void conversionAndGeocodingShareOneDeadlineAndExpiredWorkMakesNoQuery() {
        var calls = new AtomicInteger();
        var budgets = new java.util.ArrayList<Long>();
        var service = new AmapRoutePreview(Clock.systemUTC(), new AmapRoutePreview.WebQuery() {
            @Override public com.fasterxml.jackson.databind.JsonNode get(String path, Map<String, String> params) {
                throw new AssertionError("must use deadline-aware query");
            }
            @Override public com.fasterxml.jackson.databind.JsonNode get(String path, Map<String, String> params, long timeout, StageGate gate) throws java.io.IOException {
                gate.start();
                budgets.add(timeout);
                calls.incrementAndGet();
                if (path.contains("convert")) {
                    try { Thread.sleep(30); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                    return json.readTree("{\"status\":\"1\",\"locations\":\"116.397499,39.908722\"}");
                }
                return json.readTree("{\"status\":\"0\"}");
            }
        });
        var location = fix("WGS84");
        service.enrichLocation(location, System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200), "test", StageGate.OPEN);
        assertEquals(2, calls.get());
        assertTrue(budgets.get(1) < budgets.get(0));
        assertTrue(budgets.get(0) <= 200);
        var expired = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> { throw new AssertionError("expired"); });
        assertNull(expired.enrichLocation(location, System.nanoTime() - 1, "test", StageGate.OPEN).city());
    }
}
