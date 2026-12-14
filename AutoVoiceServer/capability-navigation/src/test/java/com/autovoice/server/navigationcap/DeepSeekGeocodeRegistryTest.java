package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.ToolFailure;

import com.autovoice.server.contracts.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class DeepSeekGeocodeRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Test void configuredRestGeocoderServesActualFacade() throws Exception {
        var calls = new AtomicInteger();
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path,args) -> {
            calls.incrementAndGet();
            return JSON.readTree("{\"status\":\"1\",\"geocodes\":[{\"formatted_address\":\"北京市丰台区北京西站\",\"city\":\"北京市\",\"district\":\"丰台区\",\"level\":\"兴趣点\",\"location\":\"116.321,39.895\"}]}");
        });
        var bound = binding(planner);
        var result = JSON.readTree(bound.execute("{\"destinations\":[\"北京西站\"],\"city\":\"北京\"}",
                com.autovoice.server.contracts.NavigationTrace.NONE));
        assertEquals(1,result.path("destinations").get(0).path("candidates").size());
        assertEquals(1,calls.get());
    }
    @Test void restFailureDoesNotFallBackToIdentityStrippingMcp() {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path,args) -> {throw new java.io.IOException("private detail");});
        var error = assertThrows(ToolFailure.class, () -> planner.geocode("{\"address\":\"北京西站\"}"));
        assertEquals("AMap geocode unavailable",error.getMessage());
        assertNull(error.getCause());
    }
    private static NavigationCapability.Bound binding(AmapRoutePreview planner) {
        String schema="{\"type\":\"object\",\"properties\":{\"address\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"keywords\":{\"type\":\"string\"}}}";
        var geo=new FunctionTool("maps_geo","",schema,com.autovoice.server.contracts.ToolExecutionTraits.INDEPENDENT_QUERY);
        var search=new FunctionTool("maps_text_search","",schema,com.autovoice.server.contracts.ToolExecutionTraits.INDEPENDENT_QUERY);
        return new NavigationCapability((name,args,maps) ->
                "{\"pois\":[{\"name\":\"北京西站\",\"address\":\"莲花池东路118号\",\"city\":\"北京市\"}]}",
                NavigationSearchPolicy.DEFAULT, endpoint -> planner)
                .bind("", Map.of(geo.name(),geo,search.name(),search), (name,args) -> { throw new AssertionError(name); });
    }
}
