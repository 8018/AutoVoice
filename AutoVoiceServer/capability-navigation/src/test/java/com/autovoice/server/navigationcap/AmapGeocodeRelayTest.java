package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AmapGeocodeRelayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Test void keepsOriginalIdentityFieldsForWebPlaceVerification() throws Exception {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {
            assertEquals("/v3/geocode/geo", path);
            assertEquals(Map.of("address", "北京市永外大街北京南站", "city", "北京"), params);
            return JSON.readTree("""
                {"status":"1","geocodes":[{"formatted_address":"北京市丰台区永外大街北京南站",
                "city":"北京市","district":"丰台区","location":"116.3785,39.8652","level":"兴趣点"}]}
                """);
        });
        var result = JSON.readTree(planner.geocode("{\"address\":\"北京市永外大街北京南站\",\"city\":\"北京\",\"key\":\"must-not-forward\"}", StageGate.OPEN));
        assertEquals("北京市丰台区永外大街北京南站", result.path("geocodes").get(0).path("formatted_address").asText());
        assertEquals("兴趣点", result.path("geocodes").get(0).path("level").asText());
        assertFalse(result.toString().contains("must-not-forward"));
    }
    @Test void providerErrorsAreSanitizedWithoutFallback() {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) ->
                JSON.readTree("{\"status\":\"0\",\"info\":\"secret-address-and-key\",\"geocodes\":[]}"));
        var error = assertThrows(ToolFailure.class, () -> planner.geocode("{\"address\":\"北京南站\"}", StageGate.OPEN));
        assertFalse(error.toString().contains("secret-address"));
        assertNull(error.getCause());
    }
    @Test void rejectsInvalidArgumentsBeforeNetwork() {
        var calls = new AtomicInteger();
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {calls.incrementAndGet();return JSON.createObjectNode();});
        for (String args : new String[]{"{}", "[]", "null", "{\"address\":17}", "{\"address\":\" \"}", "{\"address\":\"x\",\"city\":17}"})
            assertThrows(ToolFailure.class, () -> planner.geocode(args, StageGate.OPEN));
        assertEquals(0, calls.get());
    }
    @Test void preservesEmptyResultsAndNeverAddsGuessedIdentity() throws Exception {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> JSON.readTree("{\"status\":\"1\",\"geocodes\":[]}"));
        assertTrue(JSON.readTree(planner.geocode("{\"address\":\"北京南站\"}", StageGate.OPEN)).path("geocodes").isEmpty());
    }
    @Test void missingArrayAndTransportErrorFailClosed() {
        for (boolean transport : new boolean[]{false,true}) {
            var planner = new AmapRoutePreview(Clock.systemUTC(), (path, params) -> {
                if (transport) throw new java.io.IOException("credential-bearing-url");
                return JSON.createObjectNode().put("status","1");
            });
            var error = assertThrows(ToolFailure.class, () -> planner.geocode("{\"address\":\"北京南站\"}", StageGate.OPEN));
            assertFalse(error.toString().contains("credential-bearing"));
            assertNull(error.getCause());
        }
    }
}
