package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** NAV2-AR17 / A01 / D02: public-fixture RED tests, written before the next fix. */
class NavigationNamedPlaceAcceptanceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SQUARE_RESULTS = """
        {"pois":[
          {"name":"天安门广场","city":"北京市","location":"116.3975,39.9087"},
          {"name":"天安门广场咖啡店","city":"北京市","location":"116.3980,39.9080"},
          {"name":"天安门广场停车场","city":"北京市","location":"116.3990,39.9070"}
        ]}
        """;
    private static Map<String,FunctionTool> tools() {
        return Map.of("maps_text_search",new FunctionTool("maps_text_search","",
                "{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"}}}"));
    }
    private static List<String> names(JsonNode candidates) {
        return StreamSupport.stream(candidates.spliterator(),false).map(p->p.path("poiname").asText()).toList();
    }
    private static Map<String,FunctionTool> toolsWithDetail() {
        var result=new java.util.HashMap<>(tools());
        result.put("maps_search_detail",new FunctionTool("maps_search_detail","",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}}}"));
        return result;
    }
    @Test void searchSummaryWithoutCityIsVerifiedThroughSamePoiDetails() throws Exception {
        var calls=new java.util.ArrayList<String>();
        var facade=new NavigationToolFacade(toolsWithDetail(),(name,args)->{
            calls.add(name);
            if(name.equals("maps_text_search"))return """
                {"pois":[{"id":"public-square","name":"天安门广场"},
                         {"id":"public-shop","name":"天安门广场咖啡店"}]}
                """;
            assertEquals("maps_search_detail",name);
            assertTrue(args.contains("public-square"));
            return "{\"pois\":[{\"id\":\"public-square\",\"name\":\"天安门广场\",\"city\":\"北京市\",\"location\":\"116.3975,39.9087\"}]}";
        });
        var result=JSON.readTree(facade.resolve("""
            {"destinations":["北京天安门广场"],"city":"北京"}
            """));
        assertEquals(List.of("天安门广场"),names(result.path("destinations").get(0).path("candidates")));
        assertEquals(List.of("maps_text_search","maps_search_detail"),calls);
    }
    @Test void detailEnrichmentCannotPromoteWrongIdentityOrUnknownCity() throws Exception {
        for(String details:List.of(
                "{\"id\":\"public-square\",\"name\":\"天安门广场\",\"location\":\"116.3975,39.9087\"}",
                "{\"id\":\"public-square\",\"name\":\"北京天安门广场\",\"location\":\"121.47,31.23\"}",
                "{\"id\":\"public-square\",\"name\":\"天安门广场\",\"city\":\"上海市\",\"location\":\"121.47,31.23\"}",
                "{\"id\":\"public-square\",\"name\":\"天安门广场咖啡店\",\"city\":\"北京市\",\"location\":\"116.3975,39.9087\"}",
                "{\"id\":\"different-poi\",\"name\":\"天安门广场\",\"city\":\"北京市\",\"location\":\"116.3975,39.9087\"}")) {
            var queried=new java.util.concurrent.atomic.AtomicInteger();
            var facade=new NavigationToolFacade(toolsWithDetail(),(name,args)->{
                if(name.equals("maps_text_search"))return "{\"pois\":[{\"id\":\"public-square\",\"name\":\"天安门广场\"}]}";
                queried.incrementAndGet();return "{\"pois\":["+details+"]}";
            });
            var result=JSON.readTree(facade.resolve("""
                {"destinations":["北京天安门广场"],"city":"北京"}
                """));
            assertEquals(1,queried.get());
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }
    @Test void cityQualifiedNamedSquareReturnsRootOnly() throws Exception {
        var facade = new NavigationToolFacade(tools(),(name,args)->SQUARE_RESULTS);
        var result = JSON.readTree(facade.resolve("""
            {"destinations":["北京天安门广场"],"city":"北京","constraints":[{}]}
            """));
        assertEquals(List.of("天安门广场"),names(result.path("destinations").get(0).path("candidates")));
    }
    @Test void namedSquareDoesNotAcceptItsShopsOrParking() throws Exception {
        var facade = new NavigationToolFacade(tools(),(name,args)->SQUARE_RESULTS);
        var result = JSON.readTree(facade.resolve("""
            {"destinations":["天安门广场"],"city":"北京","constraints":[{}]}
            """));
        assertEquals(List.of("天安门广场"),names(result.path("destinations").get(0).path("candidates")));
    }
    @Test void orderedTripKeepsTheNamedSquareAndBothStations() throws Exception {
        var facade = new NavigationToolFacade(tools(),(name,args)->{
            if(args.contains("广场"))return SQUARE_RESULTS;
            String station=args.contains("北京南站")?"北京南站":"北京西站";
            return "{\"pois\":[{\"name\":\""+station+"\",\"city\":\"北京市\",\"location\":\"116.38,39.87\"}]}";
        });
        var stops=JSON.readTree(facade.resolve("""
            {"destinations":["北京天安门广场","北京南站","北京西站"],"city":"北京","constraints":[{},{},{}]}
            """)).path("destinations");
        assertEquals(3,stops.size());
        for(int i=0;i<3;i++)assertEquals(List.of(List.of("天安门广场","北京南站","北京西站").get(i)),names(stops.get(i).path("candidates")));
    }
    @Test void cityNormalizationMustNotAdmitAnotherCity() throws Exception {
        var facade=new NavigationToolFacade(tools(),(name,args)->
                "{\"pois\":[{\"name\":\"天安门广场\",\"city\":\"上海市\",\"location\":\"121.47,31.23\"}]}");
        var result=JSON.readTree(facade.resolve("""
            {"destinations":["北京天安门广场"],"city":"北京","constraints":[{}]}
            """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
    }
    @Test void normalizationRequiresVerifiedProviderCity() throws Exception {
        var facade=new NavigationToolFacade(tools(),(name,args)->
                "{\"pois\":[{\"name\":\"天安门广场\",\"location\":\"116.3975,39.9087\"}]}");
        var result=JSON.readTree(facade.resolve("""
            {"destinations":["北京天安门广场"],"city":"北京"}
            """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
    }
    @Test void genericSquareQueryStillReturnsDifferentSquares() throws Exception {
        var facade=new NavigationToolFacade(tools(),(name,args)->
                "{\"pois\":[{\"name\":\"天安门广场\",\"city\":\"北京市\",\"location\":\"116.3975,39.9087\"},{\"name\":\"文化广场\",\"city\":\"北京市\",\"location\":\"116.4,39.9\"}]}");
        var result=JSON.readTree(facade.resolve("""
            {"destinations":["广场"],"city":"北京"}
            """));
        assertEquals(List.of("天安门广场","文化广场"),names(result.path("destinations").get(0).path("candidates")));
    }
    @Test void cityWordInsideAProperNameMustNotBeDeleted() throws Exception {
        var facade=new NavigationToolFacade(tools(),(name,args)->
                "{\"pois\":[{\"name\":\"广场\",\"city\":\"北京市\",\"location\":\"116.3975,39.9087\"}]}");
        var result=JSON.readTree(facade.resolve("""
            {"destinations":["北京广场"],"city":"北京"}
            """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
    }
}
