package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.contracts.tools.FunctionTool;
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
            if (path.equals("/v3/place/text")) return JSON.readTree("""
                {"status":"1","pois":[{"name":"北京西站","children":[
                  {"name":"北京西站南广场","location":"116.32,39.893"},
                  {"name":"北京西站北广场","location":"116.32,39.896"},
                  {"name":"北京西站南广场地下停车场","location":"116.321,39.893"},
                  {"name":"北京西站(公交站)","location":"116.32,39.895"},
                  {"name":"北京西站东广场","location":"114,22"}]}]}
                """);
            return JSON.readTree("{\"status\":\"1\",\"geocodes\":[{\"formatted_address\":\"北京市丰台区北京西站\",\"city\":\"北京市\",\"district\":\"丰台区\",\"level\":\"兴趣点\",\"location\":\"116.321,39.895\"}]}");
        });
        var bound = binding(planner);
        var result = JSON.readTree(bound.execute("{\"destinations\":[\"北京西站\"],\"city\":\"北京\"}",
                com.autovoice.server.navigationcap.NavigationTrace.NONE));
        var points = result.path("destinations").get(0).path("candidates");
        assertEquals(3,points.size());
        assertTrue(points.toString().contains("南广场地下停车场"));
        assertTrue(points.toString().contains("北广场"));
        assertEquals(2,calls.get());
    }
    @Test void separatesTerminalsAndDirectionsAndRejectsClosedOrUnrelatedPoints() throws Exception {
        var hub = JSON.readTree("""
            {"poiname":"首都机场","lat":40.08,"lon":116.6}
            """);
        var access = new HubAccessPoints((path,args) -> JSON.readTree("""
            {"status":"1","pois":[
              {"name":"首都机场1号航站楼(暂停营业)","location":"116.59,40.08"},
              {"name":"首都机场T1航站楼(国内出发)","location":"116.59,40.08"},
              {"name":"首都机场2号航站楼(国内到达)","location":"116.58,40.08"},
              {"name":"首都机场2号航站楼(国内出发)","location":"116.581,40.08"},
              {"name":"首都机场T3航站楼(国内到达)","location":"116.61,40.08"},
              {"name":"首都机场T3航站楼(国内出发)","location":"116.611,40.08"},
              {"name":"其他机场T2航站楼","location":"116.62,40.08"}]}
            """));
        var roots = JSON.createArrayNode().add(hub);
        var points = access.expand("北京",roots, StageGate.OPEN);
        assertEquals(4,points.size());
        assertTrue(points.toString().contains("T2航站楼国内到达"));
        assertTrue(points.toString().contains("T3航站楼国内出发"));
        assertTrue(new HubAccessPoints((path,args) -> {throw new java.io.IOException();}).expand("北京",roots, StageGate.OPEN).isEmpty());
    }
    @Test void multipleStationsIncludeAccessPointsForEachStation() throws Exception {
        var roots = JSON.createArrayNode();
        for (String name : java.util.List.of("福田站","深圳站","深圳北站")) {
            roots.addObject().put("poiname",name).put("lat",22.5).put("lon",114.1);
        }
        var access = new HubAccessPoints((path,args) -> {
            var data = JSON.createObjectNode().put("status","1");
            var points = data.putArray("pois");
            for (String suffix : java.util.List.of("东广场","西广场","地下停车场","P1停车场")) {
                points.addObject().put("name",args.get("keywords")+suffix).put("location","114.101,22.51");
            }
            return data;
        });
        var points = access.expand("深圳",roots, StageGate.OPEN);
        assertEquals(9,points.size());
        for (var root : roots) assertTrue(points.toString().contains(root.path("poiname").asText()+"地下停车场"));
    }

    @Test void restFailureDoesNotFallBackToIdentityStrippingMcp() {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path,args) -> {throw new java.io.IOException("private detail");});
        var error = assertThrows(ToolFailure.class, () -> planner.geocode("{\"address\":\"北京西站\"}", StageGate.OPEN));
        assertEquals("AMap geocode unavailable",error.getMessage());
        assertNull(error.getCause());
    }
    private static NavigationCapability.Bound binding(AmapRoutePreview planner) {
        String schema="{\"type\":\"object\",\"properties\":{\"address\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"keywords\":{\"type\":\"string\"}}}";
        var geo=new FunctionTool("maps_geo","",schema,com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY);
        var search=new FunctionTool("maps_text_search","",schema,com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY);
        return new NavigationCapability((gate,name,args,maps) ->
                "{\"pois\":[{\"name\":\"北京西站\",\"address\":\"莲花池东路118号\",\"city\":\"北京市\"}]}",
                NavigationSearchPolicy.DEFAULT, endpoint -> planner)
                .bind("", Map.of(geo.name(),geo,search.name(),search), (name,args, gate) -> { throw new AssertionError(name); });
    }
}
