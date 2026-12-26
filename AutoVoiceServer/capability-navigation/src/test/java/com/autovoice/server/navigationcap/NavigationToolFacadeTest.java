package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NavigationToolFacadeTest {
    @Test void boundQueryKeepsHubAndOneCityLookupForTheEntireTrip() {
        var city = new AtomicInteger();
        var points = new AtomicInteger();
        var map = new AmapRoutePreview(java.time.Clock.systemUTC(), (path, params) -> {
            points.incrementAndGet();
            return JSON.createObjectNode().put("status", "1").set("pois", JSON.createArrayNode());
        });
        var calls = new ArrayList<String>();
        var bound = new NavigationCapability(null, NavigationSearchPolicy.DEFAULT, ignored -> map)
                .bind("https://offline.invalid", tools(), (tool, args, gate) -> {
                    if (tool.equals("maps_regeocode")) {
                        city.incrementAndGet();
                        return JSON.createObjectNode().put("city", "上海市").toString();
                    }
                    assertEquals("maps_text_search", tool);
                    var word = text(args, "keywords");
                    calls.add(word);
                    var output = JSON.createObjectNode();
                    output.putArray("pois").addObject().put("name", word).put("city", "上海市").put("location", "121.43,31.19");
                    return output.toString();
                });
        var result = bound.query("先去上海虹桥站，再去静安寺，最后到上海虹桥站，别走高速", """
                {"destinations":["上海虹桥站","静安寺","上海虹桥站"],"location":"121.43,31.19"}
                """, com.autovoice.server.navigationcap.NavigationTrace.NONE);
        assertEquals(0, points.get());
        assertEquals(1, city.get());
        assertEquals(List.of("上海虹桥站", "静安寺"), calls);
        assertEquals("上海虹桥站", result.stops().getFirst().result().places().getFirst().name());
        assertEquals(result.stops().getFirst().result(), result.stops().getLast().result());
    }

    @Test void emptyOptionalConstraintsStillAllowCandidateLookup() {
        var facade = new NavigationToolFacade(tools(), (tool, args) -> """
            {"pois":[{"name":"星巴克","city":"上海市","location":"121.43,31.19"}]}
            """);
        var result = facade.query("导航回家，先去星巴克", """
                {"destinations":["星巴克","家"],"constraints":[],"city":"上海"}
                """, NavigationTrace.NONE);
        assertEquals("星巴克", result.stops().getFirst().result().places().getFirst().name());
        assertEquals("home", result.stops().getLast().result().savedRef());
        assertThrows(IllegalArgumentException.class, () -> facade.query("先去星巴克再回家", """
                {"destinations":["星巴克","家"],"constraints":[{"brand":"星巴克"}]}
                """, NavigationTrace.NONE));
    }

    @Test void typedBrandEvidenceKeepsSourceAndObservationTime() {
        var facade = new NavigationToolFacade(tools(), (tool, args) -> """
            {"pois":[{"name":"星巴克甲店","city":"上海市","location":"121.43,31.19"}]}
            """);
        var place = facade.query("找星巴克", """
                {"destinations":["星巴克"],"city":"上海","constraints":[{"brand":"星巴克"}]}
                """, com.autovoice.server.navigationcap.NavigationTrace.NONE).stops().getFirst().result().places().getFirst();
        var proof = place.evidence().getFirst();
        assertEquals("amap_poi", proof.source());
        assertEquals("name", proof.field());
        assertEquals("星巴克甲店", proof.value());
        assertTrue(proof.retrievedAt().toEpochMilli() > 0);
    }

    @Test void typedQueryKeepsHardConstraintOnAllStopsWithOrWithoutModelPreference() throws Exception {
        var calls = new ArrayList<String>();
        var facade = new NavigationToolFacade(tools(), (tool, arguments) -> {
            assertEquals("maps_text_search", tool);
            var word = text(arguments, "keywords");
            calls.add(word);
            return "{\"pois\":[{\"name\":\"" + word + "\",\"city\":\"上海市\",\"location\":\"121.43,31.19\"}]}";
        });
        var request = JSON.createObjectNode().put("city", "上海");
        request.putArray("destinations").add("上海虹桥站").add("静安寺").add("外滩");
        for (boolean explicit : new boolean[]{false, true}) {
            calls.clear();
            if (explicit) request.put("routePreviewPreference", "AVOID_HIGHWAYS");
            var result = facade.query("先去上海虹桥站，再去静安寺，最后到外滩，别走高速。", request.toString(),
                    com.autovoice.server.navigationcap.NavigationTrace.NONE);
            assertEquals(List.of("上海虹桥站", "静安寺", "外滩"), calls);
            assertEquals(3, result.stops().size());
            assertEquals("NAVIGATE", result.query().purpose().name());
            assertTrue(result.query().preferences().isEmpty());
            assertEquals("AVOID_HIGHWAYS", result.query().requirements().iterator().next().name());
        }
    }

    private static String text(String json, String field) {
        try { return JSON.readTree(json).required(field).textValue(); }
        catch (java.io.IOException ex) { throw new AssertionError(ex); }
    }

    @Test void coffeeShopCategoryRequiresVerifiedCafeTypeNearTheRequestedStation() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (tool, args) -> switch (tool) {
            case "maps_text_search" -> """
                    {"pois":[{"name":"北京南站","city":"北京市","location":"116.38,39.87"}]}
                    """;
            case "maps_around_search" -> """
                    {"pois":[{"name":"车站咖啡店","id":"office"},{"name":"站内咖啡","id":"cafe"}]}
                    """;
            case "maps_search_detail" -> args.contains("office") ? """
                    {"id":"office","type":"公司企业;公司","city":"北京市","location":"116.38,39.87"}
                    """ : """
                    {"id":"cafe","type":"餐饮服务;咖啡厅","city":"北京市","location":"116.38,39.87"}
                    """;
            default -> throw new AssertionError(tool);
        });
        for (var category : List.of("咖啡厅","咖啡店")) {
            var args = JSON.createObjectNode().put("city","北京").put("reference","北京南站");
            args.putArray("destinations").add("咖啡店");
            args.putArray("constraints").addObject().put("category",category);
            var rows = JSON.readTree(facade.resolve(args.toString())).path("destinations").get(0).path("candidates");
            assertEquals(1, rows.size(), category);
            assertEquals("站内咖啡", rows.get(0).path("poiname").asText());
            assertEquals("餐饮服务;咖啡厅", rows.get(0).path("conditionEvidence").get(0).path("value").asText());
            assertTrue(rows.get(0).path("matchSummary").asText().contains("咖啡厅"));
        }
    }
    @Test void namedLakeShowsOnlyTheLakeIncludingItsOfficialScenicName() throws Exception {
        var facade = new NavigationToolFacade(tools(), (tool, args) -> {
            assertEquals("maps_text_search", tool);
            return """
                    {"pois":[{"name":"东湖·香榭水岸","city":"武汉市","location":"114.38,30.55"},
                             {"name":"东湖绿道","city":"武汉市","location":"114.37,30.56"},
                             {"name":"东湖生态旅游风景区","city":"武汉市","location":"114.38,30.56"},
                             {"name":"东湖别墅","city":"北京市","location":"116.46,40.01"},
                             {"name":"东湖(公交站)","city":"北京市","location":"116.47,40.01"},
                             {"name":"东湖","city":"北京市","location":"116.46,40.02"}]}
                    """;
        });
        for (var entry : Map.of("武汉", "东湖生态旅游风景区", "北京", "东湖").entrySet()) {
            for (String query : List.of("东湖", entry.getKey() + "东湖")) {
                var args = JSON.createObjectNode().put("locationReferenceCity", entry.getKey());
                args.putArray("destinations").add(query);
                var rows = JSON.readTree(facade.resolve(args.toString())).path("destinations").get(0).path("candidates");
                assertEquals(1, rows.size(), query);
                assertEquals(entry.getValue(), rows.get(0).path("poiname").asText());
            }
        }
    }

    @Test void aCitySplitFromTheFinalStationDoesNotConstrainTheLocalWaypoint() {
        for (String station : List.of("深圳北站", "北站")) {
            var cities = new ArrayList<String>();
            var facade = new NavigationToolFacade(tools(), (tool, args) -> {
                assertEquals("maps_text_search", tool);
                cities.add(text(args, "city"));
                return """
                    {"pois":[{"name":"保定东湖公园","city":"保定市","location":"115.5,38.9"},
                             {"name":"深圳北站","city":"深圳市","location":"114.03,22.61"}]}
                    """;
            });
            var args = JSON.createObjectNode().put("city", "深圳").put("locationReferenceCity", "保定市");
            args.putArray("destinations").add(station).add("东湖公园");
            var result = facade.query("导航去深圳北站，途经东湖公园", args.toString(), NavigationTrace.NONE);
            assertEquals(List.of("保定市", "深圳"), cities);
            assertEquals("保定东湖公园", result.stops().getFirst().result().places().getFirst().name());
            assertEquals("深圳北站", result.stops().getLast().result().places().getFirst().name());
        }
    }

    @Test void cityScopeBelongsToItsStopAndUnattachedExplicitScopeIsPreserved() throws Exception {
        var cities = new ArrayList<String>();
        var facade = new NavigationToolFacade(tools(), (tool, args) -> {
            assertEquals("maps_text_search", tool);
            cities.add(text(args, "city"));
            return "{}";
        });
        facade.resolve("""
            {"destinations":["保定东湖公园","郑州东站","深圳北站"],"city":"深圳","locationReferenceCity":"北京"}
            """);
        assertEquals(List.of("保定", "郑州", "深圳"), cities);
        cities.clear();
        facade.resolve("""
            {"destinations":["东湖公园","爱情广场"],"city":"保定","locationReferenceCity":"上海"}
            """);
        assertEquals(List.of("保定", "保定"), cities);
    }

    @Test void localShortNamesDoNotAdmitDifferentFacilitiesOrDifferentCities() throws Exception {
        var facade = new NavigationToolFacade(tools(), (tool, args) -> """
                {"pois":[{"name":"保定东湖公园南门","city":"保定市","location":"115.55,38.91"},
                         {"name":"东湖","city":"保定市","location":"115.55,38.92"},
                         {"name":"保定东湖景区","city":"保定市","location":"115.55,38.93"},
                         {"name":"保定市东湖公园","city":"保定市","location":"115.55,38.94"},
                         {"name":"东湖公园","city":"深圳市","location":"114.03,22.61"},
                         {"name":"保定东站","city":"保定市","location":"115.59,38.97"},
                         {"name":"保定东站(公交站)","city":"保定市","location":"115.59,38.98"}]}
                """);
        var stops = JSON.readTree(facade.resolve("""
            {"destinations":["东湖公园","东站"],"locationReferenceCity":"保定市"}
            """)).path("destinations");
        assertEquals(1, stops.get(0).path("candidates").size());
        assertEquals("保定市东湖公园", stops.get(0).path("candidates").get(0).path("poiname").asText());
        assertEquals(1, stops.get(1).path("candidates").size());
        assertEquals("保定东站", stops.get(1).path("candidates").get(0).path("poiname").asText());
    }

    @Test void namedLakeFacilitiesRemainSelectableWhenExplicitlyRequested() throws Exception {
        var facade = new NavigationToolFacade(tools(), (tool, args) -> """
                {"pois":[{"name":"镜湖","city":"绍兴市","location":"120.57,30.04"},
                         {"name":"镜湖绿道","city":"绍兴市","location":"120.58,30.04"},
                         {"name":"镜湖(公交站)","city":"绍兴市","location":"120.57,30.05"}]}
                """);
        for (var entry : Map.of("镜湖绿道","镜湖绿道","镜湖公交站","镜湖(公交站)").entrySet()) {
            var args = JSON.createObjectNode().put("locationReferenceCity", "绍兴市");
            args.putArray("destinations").add(entry.getKey());
            var rows = JSON.readTree(facade.resolve(args.toString())).path("destinations").get(0).path("candidates");
            assertEquals(1, rows.size());
            assertEquals(entry.getValue(), rows.get(0).path("poiname").asText());
        }
    }
    @Test void citylessUnscopedPoiNeedsLocationEvidenceEvenWhenNameMatches() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"name":"东湖","location":"114.39,30.56"},
                             {"name":"东湖","location":"104.08,30.61"}]}
                    """;
            case "maps_regeocode" -> args.contains("114.39") ? "{\"city\":\"武汉市\"}" : "{\"city\":\"成都市\"}";
            default -> throw new AssertionError(name);
        });
        var candidates = JSON.readTree(facade.resolve("""
                {"destinations":["东湖"],"locationReferenceCity":"成都市"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals(104.08, candidates.get(0).path("lon").asDouble());
    }

    @Test void nearestRailCandidateAcrossBoundaryCannotDisplaceSameCityStation() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> switch (name) {
            case "maps_around_search" -> """
                    {"pois":[{"name":"燕郊站","city":"廊坊市","location":"116.80,39.94"},
                             {"name":"通州站","city":"北京市","location":"116.66,39.90"}]}
                    """;
            default -> throw new AssertionError(name);
        });
        var candidates = JSON.readTree(facade.resolve("""
                {"destinations":["火车站"],"locationReferenceCity":"北京市","location":"116.79,39.94","limit":1}
                """)).path("destinations").get(0).path("candidates");
        assertEquals("通州站", candidates.get(0).path("poiname").asText());
    }
    @Test void namedLakeUsesOnlyCurrentCityUnlessUserNamesAnotherCity() throws Exception {
        var available = tools();
        available.put("maps_text_search", new FunctionTool("maps_text_search", "", schema("keywords","city","citylimit")));
        var cities = new ArrayList<String>();
        var facade = new NavigationToolFacade(available, (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (name.equals("maps_geo")) return "{\"geocodes\":[]}";
            assertEquals("maps_text_search", name);
            assertTrue(args.contains("\"citylimit\":\"true\""), args);
            cities.add(args.contains("成都市") ? "成都市" : args.contains("武汉") ? "武汉" : "");
            return """
                    {"pois":[{"name":"东湖","city":"成都市","location":"104.08,30.61"},
                             {"name":"武汉东湖","city":"武汉市","location":"114.39,30.56"}]}
                    """;
        });
        var local = JSON.readTree(facade.resolve("""
                {"destinations":["东湖"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        var remote = JSON.readTree(facade.resolve("""
                {"destinations":["武汉东湖"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals(1, local.size());
        assertEquals("东湖", local.get(0).path("poiname").asText());
        assertEquals(1, remote.size());
        assertEquals("武汉东湖", remote.get(0).path("poiname").asText());
        assertEquals(List.of("成都市","武汉"),cities);
    }
    @Test void relativeLocationWordsWithoutAFixAskForCityWithoutGeocodingAnInventedAnchor() throws Exception {
        for (String reference : List.of("附近", "这里", "当前位置", "我附近", "周边", "这儿")) {
            var calls = new AtomicInteger();
            var facade = new NavigationToolFacade(tools(), (name, args) -> {
                calls.incrementAndGet(); return "{\"pois\":[]}";
            });
            var result = JSON.readTree(facade.resolve("{\"destinations\":[\"博物馆\"],\"reference\":\""
                    + reference + "\",\"location\":\"116,91\"}"));
            assertTrue(result.path("message").asText().contains("城市"), reference);
            assertEquals(0, calls.get(), "Relative position is not a named map anchor");
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }

    @Test void relativeLocationWordsAllowKnownCityFallbackWithoutInventingNearbyCoordinates() throws Exception {
        var requests = new ArrayList<String>();
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            requests.add(args); return "{\"pois\":[]}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["博物馆"],"reference":"附近","locationReferenceCity":"上海市"}
                """));
        assertFalse(requests.isEmpty());
        assertTrue(requests.stream().allMatch(value -> value.contains("上海市")));
        // Inferred city is deliberately not persisted as the user's explicit city choice.
        assertEquals("", result.path("search").path("city").asText());
        assertTrue(requests.stream().noneMatch(value -> value.contains("附近")));
    }

    @Test void geocodeCountsPointsAndFinalSelectionExplainsExclusions() throws Exception {
        var events=new ArrayList<com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var facade=new NavigationToolFacade(tools(),(name,args)->name.equals("maps_text_search")?
                "{\"pois\":[{\"name\":\"候选一\"}]}":"{\"geocodes\":[{\"city\":\"保定市\",\"location\":\"115.4696,38.8654\"}]}");
        facade.resolve("{\"destinations\":[\"模糊地点\"],\"city\":\"保定\",\"limit\":1}",
                com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->events.add(e),"public",""));
        assertTrue(events.stream().anyMatch(e->"maps_geo".equals(e.payload().get("tool")) && Integer.valueOf(1).equals(e.payload().get("parsedResultCount"))));
        assertTrue(events.stream().anyMatch(e->"navigation_stop".equals(e.stage())
                && e.payload().get("selected") instanceof List<?> selected && selected.size()==1));
        assertFalse(events.stream().anyMatch(e->"navigation_candidate".equals(e.stage())));
    }
    @Test void simultaneousTracesStayIsolatedWhileSharingTheFacade() throws Exception {
        var a=new java.util.concurrent.CopyOnWriteArrayList<com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var b=new java.util.concurrent.CopyOnWriteArrayList<com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var gate=new java.util.concurrent.CyclicBarrier(2);
        var facade=new NavigationToolFacade(tools(),(name,args)->{
            try { gate.await(2,TimeUnit.SECONDS); } catch(Exception e) {throw new RuntimeException(e);}
            return "{\"pois\":[{\"name\":\"北京南站\",\"city\":\"北京市\",\"location\":\"116.38,39.87\"}]}";
        });
        var ta=com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->{assertEquals("a",id);a.add(e);},"a","");
        var tb=com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->{assertEquals("b",id);b.add(e);},"b","");
        String args="{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}";
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var fa=pool.submit(()->facade.resolve(args,ta));var fb=pool.submit(()->facade.resolve(args,tb));
            assertEquals(JSON.readTree(fa.get(3,TimeUnit.SECONDS)),JSON.readTree(fb.get(3,TimeUnit.SECONDS)));
        }
        assertTrue(a.stream().allMatch(e->ta.callId().equals(e.payload().get("callId"))));
        assertTrue(b.stream().allMatch(e->tb.callId().equals(e.payload().get("callId"))));
        assertFalse(ta.callId().equals(tb.callId()));
    }

    @Test void separateDiagnosticInvocationsShareTheExistingPoiRateGate() throws Exception {
        AtomicLong now=new AtomicLong();List<Long> sleeps=new ArrayList<>();
        var facade=new NavigationToolFacade(tools(),(name,args)->name.equals("maps_text_search")?
                "{\"pois\":[{\"name\":\"候选一\"}]}":"{\"geocodes\":[{\"location\":\"115.4696,38.8654\"}]}",
                now::get,millis->{sleeps.add(millis);now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));});
        String args="{\"destinations\":[\"模糊地点\"],\"city\":\"保定\",\"limit\":1}";
        facade.resolve(args,com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->{},"a",""));
        facade.resolve(args,com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->{},"b",""));
        assertEquals(List.of(400L),sleeps);
    }

    @Test void diagnosticTraceShowsPerStopQueriesAndCategoryRejectionWithoutChangingResult() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (!name.equals("maps_text_search")) return "{\"pois\":[]}";
            String place = args.contains("北京西站") ? "北京西站" : "北京南站";
            return "{\"pois\":[{\"name\":\""+place+"\",\"city\":\"北京市\",\"type\":\"交通设施服务;火车站\",\"location\":\"116.38,39.87\",\"address\":\"私人路123号\"}]}";
        });
        String args = "{\"destinations\":[\"北京南站\",\"北京西站\"],\"city\":\"北京市\",\"constraints\":[{}, {\"category\":\"咖啡厅\"}]}";
        var trace = com.autovoice.server.navigationcap.NavigationTrace.create((id,event)->events.add(event),"public","先去北京南站，再去北京西站");
        var traced = JSON.readTree(facade.resolve(args,trace));
        assertEquals(JSON.readTree(facade.resolve(args)),traced);
        assertTrue(traced.path("blocked").asBoolean());
        assertTrue(events.stream().anyMatch(e -> e.stage().equals("navigation_query") && Integer.valueOf(1).equals(e.payload().get("stopIndex"))));
        assertTrue(events.stream().anyMatch(e -> e.payload().get("rejected") instanceof java.util.Map<?,?> reasons && reasons.containsKey("category_mismatch")));
        assertTrue(events.stream().anyMatch(e -> "conditions_unverified".equals(e.payload().get("outcome"))));
        assertFalse(events.toString().contains("私人路"));
        assertFalse(events.toString().contains("116.38"));
    }

    @Test void traceSinkFailureDoesNotChangeMapFailureOrSuccessfulResult() throws Exception {
        var trace = com.autovoice.server.navigationcap.NavigationTrace.create((id,event)->{throw new IllegalStateException("sink");},"public","");
        var facade = new NavigationToolFacade(tools(), (name,args)->{throw new ToolFailure("provider unavailable");});
        assertThrows(ToolFailure.class,()->facade.resolve("{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}",trace));
        var success=new NavigationToolFacade(tools(),(name,args)->"{\"pois\":[{\"name\":\"北京南站\",\"location\":\"116.38,39.87\"}]}");
        String args="{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}";
        assertEquals(JSON.readTree(success.resolve(args)),JSON.readTree(success.resolve(args,trace)));
    }

    @Test void failedProviderStillRecordsQueryAndFinalFailure() {
        var events=new ArrayList<com.autovoice.server.contracts.telemetry.TelemetryEvent>();
        var trace=com.autovoice.server.navigationcap.NavigationTrace.create((id,e)->events.add(e),"public","");
        var facade=new NavigationToolFacade(tools(),(name,args)->{throw new ToolFailure("private provider message");});
        assertThrows(ToolFailure.class,()->facade.resolve("{\"destinations\":[\"北京南站\"],\"city\":\"北京\"}",trace));
        assertTrue(events.stream().anyMatch(e->e.stage().equals("navigation_query")&&"error".equals(e.payload().get("outcome"))));
        assertEquals("map_error",events.getLast().payload().get("outcome"));
        assertFalse(events.toString().contains("private provider message"));
    }

    @Test void cachedReferenceCityFillsOnlyMissingCityAfterExplicitDestinationParsing() throws Exception {
        for (String request : List.of(
                "{\"destinations\":[\"博物馆\"],\"locationReferenceCity\":\"上海市\"}",
                "{\"destinations\":[\"北京的博物馆\"],\"locationReferenceCity\":\"上海市\"}",
                "{\"destinations\":[\"博物馆\"],\"city\":\"北京\",\"locationReferenceCity\":\"上海市\"}")) {
            String expectedCity = request.contains("北京") ? "北京" : "上海市";
            var facade = new NavigationToolFacade(tools(), (name, args) -> {
                assertEquals("maps_text_search", name);
                assertTrue(args.contains("\"city\":\"" + expectedCity + "\""));
                return expectedCity.equals("北京")
                        ? "{\"pois\":[{\"name\":\"中国国家博物馆\",\"city\":\"北京市\",\"location\":\"116.401,39.905\"}]}"
                        : "{\"pois\":[{\"name\":\"上海博物馆\",\"city\":\"上海市\",\"location\":\"121.475,31.228\"}]}";
            });
            var result = JSON.readTree(facade.resolve(request));
            assertEquals(1, result.path("destinations").get(0).path("candidates").size());
            assertEquals(request.contains("北京") ? "北京" : "", result.path("search").path("city").asText(),
                    "an inferred city must not become an explicit remembered city");
        }
    }

    @Test void freshNearbyFallbackScopesTextToTrustedCityAndRetainsDistanceFiltering() throws Exception {
        var calls = new ArrayList<String>();
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            if ("maps_around_search".equals(name)) {
                assertTrue(args.contains("121.475,31.228"));
                assertTrue(args.contains("50000"));
                return "{\"pois\":[]}";
            }
            assertEquals("maps_text_search", name);
            assertTrue(args.contains("\"city\":\"上海市\""));
            return "{\"pois\":[{\"name\":\"上海博物馆\",\"city\":\"上海市\",\"location\":\"121.475,31.228\"},"
                    + "{\"name\":\"中国国家博物馆\",\"city\":\"北京市\",\"location\":\"116.401,39.905\"}]}";
        });
        var result = JSON.readTree(facade.resolve("{\"destinations\":[\"博物馆\"],\"location\":\"121.475,31.228\","
                + "\"locationReferenceCity\":\"上海市\"}"));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(List.of("maps_around_search", "maps_text_search"), calls);
        assertEquals(1, candidates.size());
        assertEquals("上海博物馆", candidates.get(0).path("poiname").asText());
    }

    @Test void namedAirportOutsideReferenceCityKeepsItsExplicitPlaceIdentity() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertEquals("maps_text_search", name);
            assertFalse(args.contains("上海市"));
            return "{\"pois\":[{\"name\":\"三亚凤凰国际机场\",\"city\":\"三亚市\",\"location\":\"109.414,18.303\"}]}";
        });
        var result = JSON.readTree(facade.resolve("{\"destinations\":[\"三亚凤凰国际机场\"],\"locationReferenceCity\":\"上海市\"}"));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("三亚凤凰国际机场", candidates.get(0).path("poiname").asText());
    }

    @Test void exactMuseumAndAirportEntranceNeverInheritUnrelatedReferenceCity() throws Exception {
        for (String destination : List.of("苏州博物馆", "三亚凤凰国际机场T2航站楼")) {
            var facade = new NavigationToolFacade(tools(), (name, args) -> {
                assertFalse(args.contains("上海市"), "reference city must not constrain a named destination");
                return "{}";
            });
            var request = JSON.createObjectNode().put("locationReferenceCity", "上海市");
            request.putArray("destinations").add(destination);
            // The city in the spoken name is preserved for subsequent turns.
            var result = JSON.readTree(facade.resolve(request.toString()));
            assertEquals(destination.substring(0, 2), result.path("search").path("city").asText());
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }
    @Test
    void referenceCityAdministrativeSuffixKeepsSameStationAnchor() throws Exception {
        for (String reference : List.of("北京南站", "北京市北京南站")) {
            var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
                case "maps_text_search" -> "{\"pois\":[{\"id\":\"station\",\"name\":\"北京南站\",\"city\":\"北京市\"}]}";
                case "maps_search_detail" -> "{\"id\":\"station\",\"name\":\"北京南站\",\"city\":\"北京市\",\"location\":\"116.378,39.865\"}";
                case "maps_around_search" -> "{\"pois\":[{\"name\":\"附近充电站\",\"city\":\"北京市\",\"location\":\"116.379,39.866\"}]}";
                default -> "{}";
            });
            var request = JSON.createObjectNode().put("city", "北京市").put("reference", reference);
            request.putArray("destinations").add("北京市北京南站周边的充电站");
            var result = JSON.readTree(facade.resolve(request.toString()));
            var candidates = result.path("destinations").get(0).path("candidates");
            assertEquals(1, candidates.size());
            assertEquals("附近充电站", candidates.get(0).path("poiname").asText());
            assertEquals("充电站", result.path("search").path("query").asText());
        }
    }

    @Test
    void namedAirportAcceptsAdministrativeCitySuffixInFullDestination() throws Exception {
        for (String city : List.of("三亚", "三亚市")) {
            var facade = new NavigationToolFacade(tools(), (name, args) -> name.equals("maps_text_search") ? """
                    {"pois":[{"name":"三亚凤凰国际机场","city":"三亚市","location":"109.414,18.303"},
                             {"name":"三亚凤凰国际机场T1航站楼","city":"三亚市","location":"109.415,18.303"},
                             {"name":"三亚凤凰国际机场停车场","city":"三亚市","location":"109.416,18.303"}]}
                    """ : "{}");
            var request = JSON.createObjectNode().put("city", city);
            request.putArray("destinations").add("三亚市凤凰国际机场");
            var result = JSON.readTree(facade.resolve(request.toString()));
            var candidates = result.path("destinations").get(0).path("candidates");
            assertEquals(1, candidates.size());
            assertEquals("三亚凤凰国际机场", candidates.get(0).path("poiname").asText());
            assertEquals("三亚市凤凰国际机场", result.path("search").path("query").asText());
        }
    }

    @Test
    void airportCitySuffixNormalizationAlsoAllowsSameIdDetailEnrichment() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> "{\"pois\":[{\"id\":\"airport\",\"name\":\"三亚凤凰国际机场\"}]}";
            case "maps_search_detail" -> """
                    {"id":"airport","name":"三亚凤凰国际机场","city":"三亚市","location":"109.414,18.303"}
                    """;
            default -> "{}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["三亚市凤凰国际机场"],"city":"三亚市"}
                """));
        assertEquals(1, result.path("destinations").get(0).path("candidates").size());
    }

    @Test
    void airportCitySuffixNormalizationDoesNotRemoveInteriorCharactersOrWrongCity() throws Exception {
        for (String destination : List.of("三亚凤凰机场", "海口市凤凰机场")) {
            var facade = new NavigationToolFacade(tools(), (name, args) -> name.equals("maps_text_search") ? """
                    {"pois":[{"name":"三亚凤凰市机场","city":"三亚市","location":"109.414,18.303"}]}
                    """ : "{}");
            var request = JSON.createObjectNode().put("city", "三亚市");
            request.putArray("destinations").add(destination);
            var result = JSON.readTree(facade.resolve(request.toString()));
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }

    @Test
    void cityQualifiedBrandKeepsBranchesAndBrandEvidence() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"星巴克(北京三里屯店)","city":"北京市","location":"116.45,39.93"},
                         {"name":"其他咖啡店","city":"北京市","location":"116.4,39.9"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["北京星巴克"],"constraints":[{"brand":"星巴克"}]}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("星巴克(北京三里屯店)", candidates.get(0).path("poiname").asText());
        assertEquals("brand", candidates.get(0).path("conditionEvidence").get(0).path("condition").asText());
    }

    @Test
    void municipalityCategoryWithoutSeparatorRemainsCategorySearch() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"星巴克咖啡","city":"北京市","location":"116.4,39.9"}]}
                """);
        var result = JSON.readTree(facade.resolve("{\"destinations\":[\"北京咖啡店\"]}"));
        assertEquals("咖啡店", result.path("search").path("query").asText());
        assertEquals(1, result.path("destinations").get(0).path("candidates").size());
    }

    @Test
    void registeredAirportAliasMustBeReverifiedInSameIdDetail() throws Exception {
        for (String verifiedAlias : List.of("虹桥机场", "其他别名")) {
            var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
                case "maps_text_search" -> "{\"pois\":[{\"id\":\"root\",\"name\":\"上海国际机场\",\"alias\":\"虹桥机场\"}]}";
                case "maps_search_detail" -> "{\"id\":\"root\",\"name\":\"上海国际机场\",\"alias\":\"" + verifiedAlias
                        + "\",\"city\":\"上海市\",\"location\":\"121.33,31.20\"}";
                default -> "{}";
            });
            var result = JSON.readTree(facade.resolve("{\"locationReferenceCity\":\"上海市\",\"destinations\":[\"虹桥机场\"],\"location\":\"121.4,31.2\"}"));
            assertEquals(verifiedAlias.equals("虹桥机场") ? 1 : 0,
                    result.path("destinations").get(0).path("candidates").size());
        }
    }

    @Test
    void exactStationKeepsFullIdentityAndExhaustedReplayDoesNotFuzzyFill() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> name.equals("maps_text_search") ? """
                {"pois":[{"name":"北京南站地铁站","location":"116.38,39.86"},
                         {"name":"北海南站公交站","location":"116.39,39.86"},
                         {"name":"北京南站东门","location":"116.37,39.86"},
                         {"name":"北京南站","city":"北京市","location":"116.378517,39.865246"}]}
                """ : "{}");
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["导航到北京南站"],"location":"116.4,39.9"}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("北京南站", candidates.get(0).path("poiname").asText());
        assertEquals("北京南站", result.path("search").path("query").asText());
        var replay = (com.fasterxml.jackson.databind.node.ObjectNode) result.path("search").deepCopy();
        replay.putArray("destinations").add(replay.remove("query").asText());
        replay.set("excluded", candidates);
        var exhausted = JSON.readTree(facade.resolve(replay.toString()));
        assertTrue(exhausted.path("destinations").get(0).path("candidates").isEmpty());
        replay.remove("excluded");
        replay.put("city", "天津");
        var corrected = JSON.readTree(facade.resolve(replay.toString()));
        assertEquals("天津", corrected.path("search").path("city").asText());
        assertTrue(corrected.path("destinations").get(0).path("candidates").isEmpty());
    }

    @Test
    void museumProperNameAllowsBranchesButNotOtherMuseumsOrAccessories() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"上海历史博物馆","city":"上海市","location":"121.47,31.23"},
                         {"name":"上海自然博物馆","city":"上海市","location":"121.47,31.23"},
                         {"name":"上海博物馆停车场","city":"上海市","location":"121.47,31.23"},
                         {"name":"上海博物馆(人民广场馆)","city":"上海市","location":"121.47,31.23"},
                         {"name":"上海博物馆(东馆)","city":"上海市","location":"121.54,31.22"}]}
                """);
        var exact = JSON.readTree(facade.resolve("""
                {"destinations":["带我去上海博物馆"],"city":"上海"}
                """));
        var candidates = exact.path("destinations").get(0).path("candidates");
        assertEquals(2, candidates.size());
        assertEquals("上海博物馆(人民广场馆)", candidates.get(0).path("poiname").asText());
        var branch = JSON.readTree(facade.resolve("""
                {"destinations":["上海博物馆(东馆)"],"city":"上海"}
                """));
        assertEquals(1, branch.path("destinations").get(0).path("candidates").size());
        assertEquals("上海博物馆(东馆)", branch.path("destinations").get(0).path("candidates").get(0).path("poiname").asText());
        var generic = JSON.readTree(facade.resolve("""
                {"destinations":["上海的博物馆"]}
                """));
        assertEquals("博物馆", generic.path("search").path("query").asText());
        assertEquals("上海历史博物馆", generic.path("destinations").get(0).path("candidates").get(0).path("poiname").asText());
    }

    @Test
    void museumNestedExhibitionIsNotAnotherBranchIncludingAfterCandidateExhaustion() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"上海博物馆东馆青铜馆","city":"上海市","location":"121.54,31.22"},
                         {"name":"上海博物馆(东馆)陶瓷馆","city":"上海市","location":"121.54,31.22"},
                         {"name":"上海博物馆(人民广场馆)","city":"上海市","location":"121.47,31.23"},
                         {"name":"上海博物馆(东馆)","city":"上海市","location":"121.54,31.22"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["上海博物馆"],"city":"上海"}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(List.of("上海博物馆(人民广场馆)", "上海博物馆(东馆)"),
                java.util.stream.StreamSupport.stream(candidates.spliterator(), false)
                        .map(p -> p.path("poiname").asText()).toList());
        var replay = (com.fasterxml.jackson.databind.node.ObjectNode) result.path("search").deepCopy();
        replay.putArray("destinations").add(replay.remove("query").asText());
        replay.set("excluded", candidates);
        var exhausted = JSON.readTree(facade.resolve(replay.toString()));
        assertTrue(exhausted.path("destinations").get(0).path("candidates").isEmpty(),
                "Exhausted real branches must not fall back to nested exhibition rooms");
    }

    @Test
    void onlyNestedMuseumResultsCannotSubstituteForRequestedRootOrNamedBranch() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"上海博物馆东馆青铜馆","location":"121.54,31.22"}]}
                """);
        for (String query : List.of("上海博物馆", "上海博物馆(东馆)")) {
            var result = JSON.readTree(facade.resolve(JSON.createObjectNode().put("city", "上海")
                    .set("destinations", JSON.createArrayNode().add(query)).toString()));
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }

    @Test
    void airportShortNameUsesSameIdCityEvidenceBeforeRejectingIdentity() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"id":"root","name":"上海虹桥国际机场"},
                             {"id":"terminal","name":"上海虹桥国际机场T2航站楼"},
                             {"id":"parking","name":"上海虹桥国际机场停车场"}]}
                    """;
            case "maps_search_detail" -> args.contains("root") ? """
                    {"id":"root","name":"上海虹桥国际机场","city":"上海市","location":"121.33,31.20"}
                    """ : "{}";
            default -> "{}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"locationReferenceCity":"上海市","destinations":["虹桥机场"],"location":"121.4,31.2"}
                """));
        assertEquals(1, result.path("destinations").get(0).path("candidates").size());
        assertEquals("上海虹桥国际机场", result.path("destinations").get(0).path("candidates").get(0).path("poiname").asText());
    }

    @Test
    void airportShortNameRejectsUnverifiedPrefixAndMismatchedDetailId() throws Exception {
        for (String detail : List.of(
                "{\"id\":\"root\",\"name\":\"其他虹桥国际机场\",\"city\":\"上海市\",\"location\":\"121.33,31.20\"}",
                "{\"id\":\"wrong\",\"name\":\"上海虹桥国际机场\",\"city\":\"上海市\",\"location\":\"121.33,31.20\"}")) {
            var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) ->
                    name.equals("maps_text_search") ? "{\"pois\":[{\"id\":\"root\",\"name\":\"其他虹桥国际机场\"}]}"
                    : name.equals("maps_search_detail") ? detail : "{}");
            var result = JSON.readTree(facade.resolve("{\"destinations\":[\"虹桥机场\"],\"location\":\"121.4,31.2\"}"));
            assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        }
    }

    @Test
    void resolvesCoordinateLessTerminalByItsProviderId() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"id":"root","name":"上海虹桥国际机场","address":"虹桥路2550号"},
                             {"id":"terminal","name":"上海虹桥国际机场2号航站楼","address":"申达一路1号"},
                             {"id":"departure","name":"上海虹桥国际机场2号航站楼(南出发)"}]}
                    """;
            case "maps_search_detail" -> {
                assertTrue(args.contains("terminal"));
                yield """
                        {"id":"terminal","name":"上海虹桥国际机场2号航站楼",
                         "city":"上海市","location":"121.328711,31.194180"}
                        """;
            }
            case "maps_geo" -> "{}";
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["上海虹桥机场T2航站楼"],"city":"上海","entrance":"T2航站楼"}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("上海虹桥国际机场2号航站楼", candidates.get(0).path("poiname").asText());
        assertEquals(121.328711, candidates.get(0).path("lon").asDouble());
    }

    @Test
    void namedAirportWithoutCityUsesExactIdentityWithoutChoosingUnrelatedResults() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"id":"airport","name":"三亚凤凰国际机场","address":"机场路"},
                             {"id":"terminal","name":"三亚凤凰国际机场T1航站楼"},
                             {"id":"different","name":"其他机场","city":"三亚市","location":"109.51,18.25"}]}
                    """;
            case "maps_search_detail" -> {
                assertTrue(args.contains("airport"));
                yield """
                        {"id":"airport","name":"三亚凤凰国际机场","city":"三亚市",
                         "location":"109.414038,18.303410"}
                        """;
            }
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["三亚凤凰国际机场"]}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("三亚凤凰国际机场", candidates.get(0).path("poiname").asText());
    }

    @Test
    void brandUsesDetailEvidenceWhenTextSearchHasNoCoordinates() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"id":"cafe","name":"星巴克(北京太古里臻选旗舰店)","address":"三里屯路19号"}]}
                    """;
            case "maps_search_detail" -> """
                    {"id":"cafe","name":"星巴克(北京太古里臻选旗舰店)","city":"北京市",
                     "location":"116.454755,39.934478","type":"餐饮服务;咖啡厅;星巴克咖啡"}
                    """;
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["星巴克"],"city":"北京","constraints":[{"brand":"星巴克"}]}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("name", candidates.get(0).path("conditionEvidence").get(0).path("field").asText());
    }

    @Test
    void qualifiedReferenceUsesStationDetailAndChecksChargingPoiRadius() throws Exception {
        var facade = new NavigationToolFacade(toolsWithDetail(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"id":"station","name":"北京南站","address":"永外大街车站路12号"},
                             {"id":"metro","name":"北京南站(地铁站)"},
                             {"id":"bus","name":"北海南站(公交站)"}]}
                    """;
            case "maps_around_search" -> {
                assertTrue(args.contains("116.378517,39.865246"));
                assertTrue(args.contains("\"keywords\":\"充电站\""));
                yield """
                        {"pois":[{"id":"near","name":"北京静交超级充电站"},
                                 {"id":"far","name":"异地充电站"}]}
                        """;
            }
            case "maps_search_detail" -> {
                if (args.contains("station")) yield """
                        {"id":"station","name":"北京南站","city":"北京市","location":"116.378517,39.865246"}
                        """;
                if (args.contains("near")) yield """
                        {"id":"near","name":"北京静交超级充电站","city":"北京市","location":"116.378,39.866"}
                        """;
                if (args.contains("far")) yield """
                        {"id":"far","name":"异地充电站","city":"北京市","location":"116.478,39.866"}
                        """;
                throw new AssertionError(args);
            }
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["北京南站附近的充电站"],"city":"北京","reference":"南站"}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("北京静交超级充电站", candidates.get(0).path("poiname").asText());
        assertEquals("充电桩空闲状态未知。", result.path("availabilityNotice").asText());
    }

    @Test
    void terminalSearchAcceptsEquivalentTerminalNameAndRejectsAirportShops() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"虹桥国际机场T2便利店","city":"上海市","location":"121.32,31.20"},
                         {"name":"虹桥国际机场2号航站楼","city":"上海市","location":"121.33,31.20"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["虹桥机场 T2"],"city":"上海"}
                """));
        var matches = result.path("destinations").get(0).path("candidates");
        assertEquals(1, matches.size());
        assertEquals("虹桥国际机场2号航站楼", matches.get(0).path("poiname").asText());
    }

    @Test
    void fixedCityDropsOutOfCityProviderResults() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_geo")) return "{}";
            return """
                    {"pois":[{"name":"万象城","cityname":"宁波市","location":"121.55,29.87"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["万象城"],"city":"杭州","location":"116.30,39.90"}
                """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
    }

    @Test
    void coordinateLessReferenceUsesVerifiedLandmarkBeforeAroundSearch() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"name":"人民广场","cityname":"上海市","address":"人民大道"}]}
                    """;
            case "maps_geo" -> {
                assertTrue(args.contains("上海"));
                assertTrue(args.contains("人民大道"));
                yield """
                        {"geocodes":[{"formatted_address":"上海市人民大道人民广场","city":"上海市","location":"121.47,31.23"}]}
                        """;
            }
            case "maps_around_search" -> {
                assertTrue(args.contains("121.47,31.23"));
                yield """
                        {"pois":[{"name":"咖啡店","city":"上海市","location":"121.48,31.23"}]}
                        """;
            }
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["咖啡店"],"city":"上海","reference":"人民广场"}
                """));
        assertEquals("咖啡店", result.path("destinations").get(0).path("candidates").get(0)
                .path("poiname").asText());
    }

    @Test
    void ambiguousReferenceRequestsAnAddressAndDoesNotUseVehicle() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertEquals("maps_text_search", name);
            return """
                    {"pois":[{"name":"人民广场","city":"上海市","location":"121.47,31.23"},
                             {"name":"人民广场","city":"上海市","location":"121.57,31.20"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["咖啡店"],"city":"上海","reference":"人民广场","location":"116.30,39.90"}
                """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        assertTrue(result.path("message").asText().contains("参考地点"));
    }

    @Test
    void rejectsInvalidStopInsteadOfSilentlyShorteningRoute() {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            throw new AssertionError("invalid route must be rejected before searching");
        });
        org.junit.jupiter.api.Assertions.assertThrows(ToolFailure.class, () -> facade.resolve("""
                {"destinations":["机场"," ","火车站"],"location":"116.30,39.90"}
                """));
    }

    @Test
    void recognizesSpokenHangzhouScopeWithoutModelField() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertEquals("maps_text_search", name);
            assertTrue(args.contains("\"city\":\"杭州\""));
            return """
                    {"pois":[{"name":"万象城","city":"杭州市","location":"120.22,30.25"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["杭州的万象城"]}
                """));
        assertEquals("万象城", result.path("destinations").get(0).path("candidates").get(0)
                .path("poiname").asText());
    }

    @Test
    void specifiedCityAndDistrictTakePrecedenceOverVehicleCoordinates() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertEquals("maps_text_search", name);
            assertTrue(args.contains("杭州"));
            assertTrue(args.contains("上城区"));
            return """
                    {"pois":[{"name":"万象城","address":"上城区富春路","city":"杭州市","location":"120.22,30.25"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["万象城"],"city":"杭州","district":"上城区","location":"116.30,39.90"}
                """));
        assertEquals("万象城", result.path("destinations").get(0).path("candidates").get(0)
                .path("poiname").asText());
    }

    @Test
    void referenceSearchCentersOnResolvedLandmark() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> switch (name) {
            case "maps_text_search" -> {
                assertTrue(args.contains("人民广场"));
                yield """
                        {"pois":[{"name":"人民广场","address":"黄浦区","city":"上海市","location":"121.47,31.23"}]}
                        """;
            }
            case "maps_around_search" -> {
                assertTrue(args.contains("121.47,31.23"));
                assertTrue(args.contains("咖啡店"));
                yield """
                        {"pois":[{"name":"咖啡店","address":"黄浦区","city":"上海市","location":"121.48,31.23"}]}
                        """;
            }
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["人民广场附近的咖啡店"],"city":"上海","location":"116.30,39.90"}
                """));
        assertEquals("咖啡店", result.path("destinations").get(0).path("candidates").get(0)
                .path("poiname").asText());
    }

    @Test
    void doesNotSubstituteAirportCenterForRequestedTerminal() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertEquals("maps_text_search", name);
            return """
                    {"pois":[{"name":"上海虹桥国际机场","city":"上海市","location":"121.33,31.20"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["虹桥机场 T2"],"city":"上海"}
                """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
    }

    @Test
    void keepsOnlyThreeDistinctUnseenCandidatesInNextBatch() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[
                  {"name":"门店A","city":"杭州市","location":"120.1,30.1"},
                  {"name":"门店B","city":"杭州市","location":"120.2,30.1"},
                  {"name":"门店B","city":"杭州市","location":"120.2,30.1"},
                  {"name":"门店C","city":"杭州市","location":"120.3,30.1"},
                  {"name":"门店D","city":"杭州市","location":"120.4,30.1"},
                  {"name":"门店E","city":"杭州市","location":"120.5,30.1"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["门店"],"city":"杭州","limit":5,
                 "excluded":[{"poiname":"门店A","lat":30.1,"lon":120.1}]}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(3, candidates.size());
        assertEquals("门店B", candidates.get(0).path("poiname").asText());
        assertEquals("门店D", candidates.get(2).path("poiname").asText());
    }

    @Test
    void missingPositionRequestsCityInsteadOfUnboundedNearbySearch() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["附近的充电站"]}
                """));
        assertTrue(result.path("destinations").get(0).path("candidates").isEmpty());
        assertTrue(result.path("message").asText().contains("城市"));
    }

    @Test
    void constrainedSearchMatchesNamesAndProviderCategoriesBeforeApplyingDisplayLimit() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"其他品牌","type":"餐饮服务;咖啡厅","city":"杭州市","location":"120.1,30.1"},
                         {"name":"目标品牌","type":"餐饮服务;咖啡厅","city":"杭州市","location":"120.2,30.2"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["咖啡厅"],"city":"杭州","limit":1,
                 "constraints":[{"brand":"目标品牌","category":"咖啡厅"}]}
                """));
        var candidate = result.path("destinations").get(0).path("candidates").get(0);
        assertEquals("目标品牌", candidate.path("poiname").asText());
        assertEquals("amap_poi", candidate.path("conditionEvidence").get(0).path("source").asText());
        assertTrue(candidate.path("matchSummary").asText().contains("高德"));
        assertFalse(result.path("blocked").asBoolean());
        assertTrue(result.path("search").path("constraints").isArray());
    }

    @Test
    void constrainedSearchVerifiesCategoryAndCoordinatesFromMatchingPoiDetail() throws Exception {
        var advertised = new LinkedHashMap<>(tools());
        advertised.put("maps_search_detail", new FunctionTool("maps_search_detail", "",
                """
                {"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}
                """));
        var facade = new NavigationToolFacade(advertised, (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"name":"目标品牌咖啡","id":"coffee-id","typecode":"050500"},
                             {"name":"另一目标品牌","id":"other-id","typecode":"050500"}]}
                    """;
            case "maps_search_detail" -> args.contains("coffee-id") ? """
                    {"id":"coffee-id","type":"餐饮服务;咖啡厅","city":"杭州市","location":"120.1,30.1"}
                    """ : """
                    {"id":"wrong-id","type":"餐饮服务;咖啡厅","city":"杭州市","location":"120.2,30.2"}
                    """;
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["咖啡厅"],"city":"杭州",
                 "constraints":[{"brand":"目标品牌","category":"咖啡厅"}]}
                """));
        var candidates = result.path("destinations").get(0).path("candidates");
        assertEquals(1, candidates.size());
        assertEquals("目标品牌咖啡", candidates.get(0).path("poiname").asText());
        assertEquals("type", candidates.get(0).path("conditionEvidence").get(1).path("field").asText());
    }

    @Test
    void searchesProviderAliasWithoutInferringUnregisteredFeatures() throws Exception {
        var advertised = new LinkedHashMap<>(tools());
        advertised.put("maps_search_detail", new FunctionTool("maps_search_detail", "",
                """
                {"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}
                """));
        var facade = new NavigationToolFacade(advertised, (name, args) -> switch (name) {
            case "maps_text_search" -> """
                    {"pois":[{"name":"正式名称","id":"poi-id"}]}
                    """;
            case "maps_search_detail" -> """
                    {"id":"poi-id","alias":"附近人常用名","city":"杭州市","location":"120.1,30.1"}
                    """;
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["附近人常用名"],"city":"杭州",
                 "constraints":[{"alias":"附近人常用名"}]}
                """));
        assertFalse(result.path("blocked").asBoolean());
        var candidate = result.path("destinations").get(0).path("candidates").get(0);
        assertEquals("正式名称", candidate.path("poiname").asText());
        assertEquals("alias", candidate.path("conditionEvidence").get(0).path("field").asText());
    }

    @Test
    void featureAndOpeningWithoutTrustedEvidenceBlockSelection() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"亲子餐厅","location":"120.1,30.1",
                          "openNow":true,"features":["适合带孩子"]}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["餐厅"],"city":"杭州",
                 "constraints":[{"openNow":true,"feature":"适合带孩子"}]}
                """));
        assertTrue(result.path("blocked").asBoolean());
        assertTrue(result.path("message").asText().contains("当前营业"));
        assertTrue(result.path("message").asText().contains("适合带孩子"));
    }

    @Test
    void chargingPlanUsesMissingTrustedInputsInsteadOfModelSuppliedTelemetry() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            throw new AssertionError("charging request must not fall through to location search");
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["充电站","休息区"],"city":"杭州",
                 "chargingPlan":{"mode":"charge_and_rest","minimumArrivalSoc":20,
                 "soc":85,"socSampledAt":"2026-11-13T12:00:00Z","energyPerKm":0.15}}
                """));
        assertTrue(result.path("blocked").asBoolean());
        assertTrue(result.path("message").asText().contains("路线"));
        assertTrue(result.path("message").asText().contains("荷电状态"));
        assertTrue(result.path("message").asText().contains("兼容"));
        assertTrue(result.path("message").asText().contains("能耗"));
        assertTrue(result.path("destinations").isMissingNode());
    }

    @Test
    void readOnlyRoutePreferenceSurvivesDestinationResolution() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"科技馆","location":"120.1,30.1"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["科技馆"],"city":"杭州","routePreviewPreference":"LESS_TOLLS"}
                """));
        assertEquals("LESS_TOLLS", result.path("routePreviewPreference").asText());
        assertEquals("LESS_TOLLS", result.path("search").path("routePreviewPreference").asText());
    }

    @Test
    void chargingSearchReturnsStationWithoutClaimingAvailability() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> """
                {"pois":[{"name":"新能源充电站","city":"杭州市","location":"120.1,30.1"}]}
                """);
        var result = JSON.readTree(facade.resolve("""
                {"locationReferenceCity":"杭州市","destinations":["附近的充电站"],"location":"120.1,30.1"}
                """));
        assertEquals("新能源充电站", result.path("destinations").get(0).path("candidates").get(0)
                .path("poiname").asText());
        assertTrue(result.path("availabilityNotice").asText().contains("未知"));
    }

    @Test
    void airportRecallDoesNotLoseFartherAirportBehindManyTerminals() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都\"}";
            if (name.equals("maps_geo")) return "{}";
            return """
                {"pois":[
                {"name":"成都双流国际机场T1航站楼","location":"103.95,30.57"},
                {"name":"成都双流国际机场T2航站楼","location":"103.95,30.57"},
                {"name":"成都双流国际机场停车场","location":"103.95,30.57"},
                {"name":"机场酒店","location":"103.95,30.57"},
                {"name":"成都双流国际机场","location":"103.95,30.57"},
                {"name":"成都天府国际机场","location":"104.44,30.31"}]}
                """;
        });
        var candidates = JSON.readTree(facade.resolve("{\"destinations\":[\"机场\"],\"location\":\"104.06,30.65\"}"))
                .path("destinations").get(0).path("candidates");
        assertEquals(2, candidates.size());
        assertEquals("成都双流国际机场", candidates.get(0).path("poiname").asText());
        assertEquals("成都天府国际机场", candidates.get(1).path("poiname").asText());
    }

    @Test
    void explicitlyRequestedAirportParkingIsPreserved() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) ->
                "{\"pois\":[{\"name\":\"天府机场停车场\",\"city\":\"成都市\",\"location\":\"104.44,30.31\"}]}");
        var candidates = JSON.readTree(facade.resolve("{\"locationReferenceCity\":\"成都市\",\"destinations\":[\"天府机场停车场\"],\"location\":\"104.06,30.65\"}"))
                .path("destinations").get(0).path("candidates");
        assertEquals("天府机场停车场", candidates.get(0).path("poiname").asText());
    }
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void aroundSearchReturnsNavigationReadyCoordinatesWithoutGeo() throws Exception {
        Map<String, FunctionTool> tools = tools();
        AtomicInteger geoCalls = new AtomicInteger();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> {
            if (name.equals("maps_geo")) geoCalls.incrementAndGet();
            assertTrue(args.contains("116.30,39.90"));
            return "{\"pois\":[{\"name\":\"最近咖啡店\",\"address\":\"中关村\",\"city\":\"北京市\",\"location\":\"116.31,39.91\"}]}";
        });

        JsonNode result = JSON.readTree(facade.resolve(
                "{\"locationReferenceCity\":\"北京市\",\"destinations\":[\"咖啡店\"],\"location\":\"116.30,39.90\"}"));
        JsonNode candidate = result.path("destinations").get(0).path("candidates").get(0);
        assertEquals("最近咖啡店", candidate.path("poiname").asText());
        assertEquals(39.91, candidate.path("lat").asDouble(), 0.0001);
        assertEquals(116.31, candidate.path("lon").asDouble(), 0.0001);
        assertEquals(0, geoCalls.get());
    }

    @Test
    void namedOrRemoteFuzzyPlaceUsesTextSearchInsteadOfVehicleCenteredSearch() throws Exception {
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            if (!name.equals("maps_text_search")) {
                throw new AssertionError("named remote place must not be searched around the vehicle: " + name);
            }
            assertTrue(args.contains("保定有大旗杆的地方"));
            return "{\"pois\":[{\"name\":\"保定爱情广场\",\"address\":\"竞秀区\","
                    + "\"city\":\"保定市\",\"location\":\"115.4696,38.8654\"}]}";
        });

        JsonNode candidate = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"保定有大旗杆的地方\"],\"location\":\"104.06,30.65\"}"))
                .path("destinations").get(0).path("candidates").get(0);

        assertEquals(List.of("maps_text_search"), calls);
        assertEquals("保定爱情广场", candidate.path("poiname").asText());
        assertEquals(38.8654, candidate.path("lat").asDouble(), 0.0001);
    }

    @Test
    void coordinateLessAroundSearchFallsBackToTextSearchBeforeGeo() throws Exception {
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            return switch (name) {
                case "maps_around_search" ->
                        "{\"pois\":[{\"name\":\"附近咖啡店\",\"address\":\"人民路\"}]}";
                case "maps_text_search" ->
                        "{\"pois\":[{\"name\":\"附近咖啡店\",\"address\":\"人民路\","
                                + "\"city\":\"成都市\",\"location\":\"104.07,30.67\"}]}";
                default -> throw new AssertionError("geocode must not be needed: " + name);
            };
        });

        JsonNode candidate = JSON.readTree(facade.resolve(
                "{\"locationReferenceCity\":\"成都市\",\"destinations\":[\"咖啡店\"],\"location\":\"104.06,30.65\"}"))
                .path("destinations").get(0).path("candidates").get(0);

        assertEquals(List.of("maps_around_search", "maps_text_search"), calls);
        assertEquals("附近咖啡店", candidate.path("poiname").asText());
    }

    @Test
    void geocodesSearchResultsMissingCoordinates() throws Exception {
        Map<String, FunctionTool> tools = tools();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> {
            if (name.equals("maps_text_search")) {
                return "{\"pois\":[{\"name\":\"爱情广场\",\"address\":\"竞秀区\"}]}";
            }
            assertTrue(args.contains("爱情广场"));
            return "{\"geocodes\":[{\"city\":\"保定市\",\"location\":\"115.4696,38.8654\"}]}";
        });

        JsonNode candidate = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"爱情广场\"],\"city\":\"保定\"}"))
                .path("destinations").get(0).path("candidates").get(0);
        assertEquals("爱情广场", candidate.path("poiname").asText());
        assertEquals(38.8654, candidate.path("lat").asDouble(), 0.0001);
    }

    @Test
    void broadAirportSearchMergesNearbyAndCitywideResultsAndDeduplicatesTerminals() throws Exception {
        Map<String, FunctionTool> tools = tools();
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> {
            calls.add(name + ":" + args);
            return switch (name) {
                case "maps_around_search" -> """
                        {"pois":[
                         {"name":"成都双流国际机场-T1航站楼","location":"103.9500,30.5700"},
                         {"name":"成都双流国际机场-T2航站楼","location":"103.9600,30.5800"}]}
                        """;
                case "maps_regeocode" -> "{\"regeocode\":{\"addressComponent\":{\"city\":\"成都市\"}}}";
                case "maps_text_search" -> """
                        {"pois":[
                         {"name":"成都双流国际机场","location":"103.9500,30.5700"},
                         {"name":"成都天府国际机场","location":"104.4410,30.3190"}]}
                        """;
                default -> throw new AssertionError("unexpected call: " + name);
            };
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"机场\"],\"location\":\"104.0665,30.5728\",\"limit\":3}"))
                .path("destinations").get(0).path("candidates");

        assertEquals(2, candidates.size());
        assertEquals("成都双流国际机场", candidates.get(0).path("poiname").asText());
        assertEquals("成都天府国际机场", candidates.get(1).path("poiname").asText());
        assertTrue(calls.stream().anyMatch(call -> call.startsWith("maps_regeocode:")));
        assertTrue(calls.stream().anyMatch(call -> call.startsWith("maps_text_search:")
                && call.contains("成都市")));
    }

    @Test
    void aroundSearchFailureFallsBackToTextSearch() throws Exception {
        Map<String, FunctionTool> tools = tools();
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> {
            calls.add(name);
            return switch (name) {
                case "maps_around_search" -> throw new ToolFailure("around temporarily unavailable");
                case "maps_text_search" ->
                        "{\"pois\":[{\"name\":\"附近咖啡店\",\"address\":\"人民路\"}]}";
                case "maps_geo" -> "{\"results\":[{\"city\":\"成都市\",\"location\":\"104.441,30.319\"}]}";
                default -> throw new AssertionError("unexpected call: " + name);
            };
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"locationReferenceCity\":\"成都市\",\"destinations\":[\"咖啡店\"],\"location\":\"104.0665,30.5728\"}"))
                .path("destinations").get(0).path("candidates");

        assertEquals("附近咖啡店", candidates.get(0).path("poiname").asText());
        assertEquals(List.of("maps_around_search", "maps_text_search", "maps_geo"), calls);
    }

    @Test
    void oneGeocodeFailureKeepsSuccessfulCandidates() throws Exception {
        Map<String, FunctionTool> tools = tools();
        AtomicInteger geoCalls = new AtomicInteger();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> {
            if (name.equals("maps_text_search")) {
                return "{\"pois\":[{\"name\":\"坏候选\",\"address\":\"未知\"},"
                        + "{\"name\":\"好候选\",\"address\":\"人民路\"}]}";
            }
            if (geoCalls.incrementAndGet() == 1) throw new ToolFailure("one POI cannot geocode");
            return "{\"results\":[{\"city\":\"成都市\",\"location\":\"104.07,30.67\"}]}";
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"目的地\"],\"city\":\"成都\"}"))
                .path("destinations").get(0).path("candidates");

        assertEquals(1, candidates.size());
        assertEquals("好候选", candidates.get(0).path("poiname").asText());
    }

    @Test
    void spacesFallbackGeocodesAcrossOneSharedFacade() throws Exception {
        AtomicLong now = new AtomicLong();
        List<Long> sleeps = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_text_search")) {
                return "{\"pois\":[{\"name\":\"候选一\"},{\"name\":\"候选二\"}]}";
            }
            return "{\"geocodes\":[{\"city\":\"保定市\",\"location\":\"115.4696,38.8654\"}]}";
        }, now::get, millis -> {
            sleeps.add(millis);
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"模糊地点\"],\"city\":\"保定\",\"limit\":2}"))
                .path("destinations").get(0).path("candidates");

        assertEquals(2, candidates.size());
        assertEquals(List.of(400L), sleeps);
    }

    @Test
    void revocationDuringBackoffBlocksTheRetry() {
        var now = new AtomicLong();
        var calls = new AtomicInteger();
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_text_search"))
                return "{\"pois\":[{\"name\":\"爱情广场\",\"address\":\"竞秀区\"}]}";
            calls.incrementAndGet();
            throw new ToolFailure("CUQPS_HAS_EXCEEDED_THE_LIMIT");
        }, now::get, millis -> now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis)));
        var scoped = new com.autovoice.server.contracts.tools.ToolCallTrace.Scoped(NavigationTrace.NONE, () -> now.get() == 0);
        org.junit.jupiter.api.Assertions.assertThrows(com.autovoice.server.contracts.StageGate.Revoked.class,
                () -> facade.resolve("{\"destinations\":[\"爱情广场\"],\"city\":\"保定\"}", scoped));
        assertEquals(1, calls.get());
        assertEquals(TimeUnit.SECONDS.toNanos(1), now.get());
    }

    @Test
    void retriesOnlyExplicitQpsFailureAfterBackoff() throws Exception {
        AtomicLong now = new AtomicLong();
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger geoCalls = new AtomicInteger();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_text_search")) {
                return "{\"pois\":[{\"name\":\"爱情广场\",\"address\":\"竞秀区\"}]}";
            }
            if (geoCalls.getAndIncrement() == 0) {
                throw new ToolFailure("API 调用失败：CUQPS_HAS_EXCEEDED_THE_LIMIT");
            }
            return "{\"geocodes\":[{\"city\":\"保定市\",\"location\":\"115.4696,38.8654\"}]}";
        }, now::get, millis -> {
            sleeps.add(millis);
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"爱情广场\"],\"city\":\"保定\"}"))
                .path("destinations").get(0).path("candidates");

        assertEquals(1, candidates.size());
        assertEquals(2, geoCalls.get());
        assertEquals(List.of(1000L), sleeps);
    }

    @Test
    void airportTextResultsWithoutCoordinatesAreGeocodedBeforeNearbyTerminals() throws Exception {
        Map<String, FunctionTool> tools = tools();
        NavigationToolFacade facade = new NavigationToolFacade(tools, (name, args) -> switch (name) {
            case "maps_around_search" -> """
                    {"pois":[
                     {"name":"成都双流国际机场T1航站楼","address":"机场迎宾大道"},
                     {"name":"成都双流国际机场T2航站楼","address":"机场北二路"},
                     {"name":"新津机场","address":"桥津上街"}]}
                    """;
            case "maps_regeocode" -> "{\"regeocode\":{\"addressComponent\":{\"city\":\"成都市\"}}}";
            case "maps_text_search" -> """
                    {"pois":[
                     {"name":"成都双流国际机场","address":"机场北二路"},
                     {"name":"成都天府国际机场","address":"空港大道"}]}
                    """;
            case "maps_geo" -> args.contains("天府")
                    ? "{\"results\":[{\"location\":\"104.441,30.319\"}]}"
                    : "{\"results\":[{\"location\":\"103.956,30.570\"}]}";
            default -> throw new AssertionError("unexpected call: " + name);
        });

        JsonNode candidates = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"机场\"],\"location\":\"104.0665,30.5728\",\"limit\":3}"))
                .path("destinations").get(0).path("candidates");

        assertEquals(3, candidates.size());
        assertEquals("成都双流国际机场", candidates.get(0).path("poiname").asText());
        assertEquals("成都天府国际机场", candidates.get(1).path("poiname").asText());
    }

    @Test
    void multiStopKeepsAlternativesEvenWithALimitOfOne() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都\"}";
            if (name.equals("maps_geo")) return "{}";
            if (args.contains("机场")) return """
                    {"pois":[
                     {"name":"成都双流国际机场","location":"103.9500,30.5700"},
                     {"name":"成都天府国际机场","location":"104.4410,30.3190"}]}
                    """;
            return """
                    {"pois":[
                     {"name":"春熙路","location":"104.0810,30.6570"},
                     {"name":"春熙路地铁站","location":"104.0820,30.6580"}]}
                    """;
        });

        JsonNode result = JSON.readTree(facade.resolve(
                "{\"destinations\":[\"春熙路\",\"机场\"],\"location\":\"104.0665,30.5728\",\"limit\":1}"));

        assertEquals(2, result.path("destinations").size());
        assertEquals(2, result.path("destinations").get(0).path("candidates").size());
        assertEquals(2, result.path("destinations").get(1).path("candidates").size());
        assertTrue(result.path("instruction").asText().contains("草稿"));
    }

    @Test
    void savedAddressIsASymbolicStopAndNeverSearchedAsAPoi() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertFalse(args.contains("回家"), "The maps provider must not receive the saved place name");
            if (name.equals("maps_geo")) return "{}";
            return "{\"pois\":[{\"name\":\"机场\",\"location\":\"104.44,30.31\"}]}";
        });

        JsonNode stops = JSON.readTree(facade.resolve("""
                {"destinations":["机场","回家"],"location":"104.06,30.65"}
                """)).path("destinations");

        assertEquals("home", stops.get(1).path("savedPlace").asText());
        assertFalse(stops.get(1).has("candidates"));
    }

    @Test
    void genericTrainStationWaypointRanksNearbyPointFirst() throws Exception {
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (name.equals("maps_around_search")) return """
                    {"pois":[
                     {"name":"外地火车站","city":"北京市","location":"116.40,39.90"},
                     {"name":"成都东站","city":"成都市","location":"104.14,30.63"}]}
                    """;
            if (name.equals("maps_text_search")) return """
                    {"pois":[{"name":"成都天府国际机场","city":"成都市","location":"104.44,30.31"}]}
                    """;
            throw new AssertionError("unexpected call: " + name);
        });

        JsonNode result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站","成都天府国际机场"],"location":"104.06,30.65"}
                """));

        assertEquals("成都东站", result.path("destinations").get(0)
                .path("candidates").get(0).path("poiname").asText());
        assertEquals(1, result.path("destinations").get(0).path("candidates").size());
        assertEquals(List.of("maps_regeocode", "maps_around_search", "maps_text_search"), calls);
    }

    @Test
    void genericTrainStationFallbackRanksLocalTextResultAndUsesCurrentCity() throws Exception {
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            return switch (name) {
                case "maps_around_search" ->
                        "{\"pois\":[{\"name\":\"外地火车站\",\"city\":\"北京市\",\"location\":\"116.40,39.90\"}]}";
                case "maps_regeocode" -> "{\"city\":\"成都市\"}";
                case "maps_text_search" -> {
                    if (!args.contains("火车站")) {
                        yield "{\"pois\":[{\"name\":\"成都天府国际机场\",\"city\":\"成都市\",\"location\":\"104.44,30.31\"}]}";
                    }
                    assertTrue(args.contains("成都市"));
                    yield """
                            {"pois":[
                             {"name":"外地火车站","city":"北京市","location":"116.40,39.90"},
                             {"name":"成都站","city":"成都市","location":"104.08,30.69"}]}
                            """;
                }
                default -> throw new AssertionError("unexpected call: " + name);
            };
        });

        JsonNode candidate = JSON.readTree(facade.resolve("""
                {"destinations":["火车站","成都天府国际机场"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates").get(0);
        assertEquals("成都站", candidate.path("poiname").asText());
        assertEquals(List.of("maps_regeocode", "maps_around_search", "maps_text_search"),
                calls.subList(0, 3));
    }

    @Test
    void genericTrainStationWithoutLocationOrNearbyResultDoesNotOpenMultiStopRoute() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) ->
                "{\"pois\":[{\"name\":\"外地火车站\",\"location\":\"116.40,39.90\"}]}");
        JsonNode missingLocation = JSON.readTree(facade.resolve("""
                {"destinations":["火车站","成都天府国际机场"]}
                """));
        assertTrue(missingLocation.path("destinations").get(0).path("candidates").isEmpty());
        assertTrue(missingLocation.path("instruction").asText().contains("不得打开路线"));

        JsonNode remoteOnly = JSON.readTree(facade.resolve("""
                {"destinations":["火车站","成都天府国际机场"],"location":"104.06,30.65"}
                """));
        assertTrue(remoteOnly.path("destinations").get(0).path("candidates").isEmpty());
        assertTrue(remoteOnly.path("instruction").asText().contains("不得打开路线"));
    }

    @Test
    void laterGenericStationStillSearchesFromCurrentVehiclePosition() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_text_search")) return """
                    {"pois":[{"name":"北京天安门","city":"北京市","location":"116.40,39.91"}]}
                    """;
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (name.equals("maps_around_search")) {
                assertTrue(args.contains("104.06,30.65"));
                return "{\"pois\":[{\"name\":\"成都东站\",\"city\":\"成都市\",\"location\":\"104.14,30.63\"}]}";
            }
            throw new AssertionError("unexpected call: " + name);
        });

        JsonNode result = JSON.readTree(facade.resolve("""
                {"destinations":["北京天安门","火车站"],"location":"104.06,30.65"}
                """));
        assertEquals("成都东站", result.path("destinations").get(1)
                .path("candidates").get(0).path("poiname").asText());
    }

    @Test
    void railSearchLocatesFirstFiltersAccessoriesAndRanksDistance() throws Exception {
        List<String> calls = new ArrayList<>();
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            calls.add(name);
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            assertEquals("maps_around_search", name);
            return """
                    {"pois":[
                      {"name":"远处火车站","city":"成都市","location":"104.8,30.65"},
                      {"name":"成都东站","city":"成都市","location":"104.14,30.63"},
                      {"name":"成都站地铁站","city":"成都市","location":"104.0601,30.6501"},
                      {"name":"火车站酒店","city":"成都市","location":"104.0601,30.6501"},
                      {"name":"成都站","city":"成都市","location":"104.08,30.69"}]}
                    """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["导航到最近的火车站"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals(List.of("maps_regeocode", "maps_around_search"), calls);
        assertEquals(2, result.size());
        assertEquals("成都站", result.get(0).path("poiname").asText());
    }

    @Test
    void railFallbackGeocodesWithResolvedCityIncludingMunicipality() throws Exception {
        var available = tools();
        available.remove("maps_around_search");
        NavigationToolFacade facade = new NavigationToolFacade(available, (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":[],\"province\":\"北京市\"}";
            assertTrue(args.contains("北京市"));
            if (name.equals("maps_text_search")) return "{\"pois\":[{\"name\":\"北京南站\",\"address\":\"永外大街\"}]}";
            return "{\"geocodes\":[{\"location\":\"116.38,39.87\"}]}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站"],"location":"116.4,39.9"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals("北京南站", result.get(0).path("poiname").asText());
    }

    @Test
    void railFallbackWithoutCurrentCityNeverPerformsNationalSearchOrGeocode() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> {
            assertTrue(name.equals("maps_regeocode") || name.equals("maps_around_search"));
            return "{}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        assertTrue(result.isEmpty());
    }

    @Test void shoppingSquareBranchesRemainDistinctWithoutAcceptingAccessoryPois() throws Exception {
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            assertEquals("maps_text_search", name);
            return """
                {"pois":[{"name":"万达广场(金牛店)","city":"成都市","location":"104.07,30.65"},
                         {"name":"万达广场（锦华路店）","city":"成都市","location":"104.08,30.65"},
                         {"name":"万达广场(金牛店)停车场","city":"成都市","location":"104.09,30.65"},
                         {"name":"万达广场(南门)","city":"成都市","location":"104.10,30.65"},
                         {"name":"万达广场(外地店)","city":"北京市","location":"116.4,39.9"}]}
                """;
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["万达广场"],"location":"104.06,30.65"}
                """)).at("/destinations/0/candidates");
        assertEquals(2, result.size());
        assertEquals("万达广场(金牛店)", result.at("/0/poiname").asText());
        assertEquals("万达广场（锦华路店）", result.at("/1/poiname").asText());
    }

    @Test void denseRailSearchStopsEnrichmentAndLeavesTimeForTheNextStop() throws Exception {
        var now = new AtomicLong();
        var calls = new AtomicInteger();
        var raw = JSON.createObjectNode();
        var pois = raw.putArray("pois");
        for (int i = 0; i < 22; i++) pois.addObject().put("name", "测试" + i + "站").put("city", "成都市");
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (name.equals("maps_text_search") && args.contains("学校")) return """
                    {"pois":[{"name":"学校","city":"成都市","location":"104.071,30.65"}]}
                    """;
            if (!name.equals("maps_geo")) return raw.toString();
            int index = calls.getAndIncrement();
            String point = index == 2 ? "104.8,30.65" : "104.0" + (9-index%5) + ",30.65";
            return "{\"geocodes\":[{\"city\":\"成都市\",\"location\":\"" + point + "\"}]}";
        }, now::get, ms -> now.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms)));
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站","学校"],"location":"104.06,30.65"}
                """)).path("destinations");
        assertEquals(3, result.get(0).path("candidates").size());
        assertEquals("测试3站", result.at("/0/candidates/0/poiname").asText());
        assertEquals("学校", result.at("/1/candidates/0/poiname").asText());
        assertEquals(4, calls.get());
        assertEquals(1200, TimeUnit.NANOSECONDS.toMillis(now.get()));
    }

    @Test void sparseRailSearchBoundsWaitEvenWithoutUsableCoordinates() {
        var now = new AtomicLong();
        var calls = new AtomicInteger();
        var raw = JSON.createObjectNode();
        var pois = raw.putArray("pois");
        for (int i = 0; i < 22; i++) pois.addObject().put("name", "测试" + i + "站");
        var facade = new NavigationToolFacade(tools(), (name, args) -> {
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (!name.equals("maps_geo")) return raw.toString();
            calls.incrementAndGet();
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(900));
            return "{}";
        }, now::get, ms -> now.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms)));
        facade.resolve("""
                {"destinations":["火车站"],"location":"104.06,30.65"}
                """);
        assertTrue(calls.get() > 0 && calls.get() <= 3);
    }

    @Test
    void mixedRailResultsResolveMissingCoordinatesBeforeChoosingNearest() throws Exception {
        NavigationToolFacade facade = new NavigationToolFacade(tools(), (name, args) -> switch (name) {
            case "maps_regeocode" -> "{\"city\":\"成都市\"}";
            case "maps_around_search" -> """
                    {"pois":[{"name":"成都东站","location":"104.14,30.63"},{"name":"成都站"}]}
                    """;
            case "maps_geo" -> "{\"geocodes\":[{\"location\":\"104.08,30.69\"}]}";
            default -> throw new AssertionError(name);
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals("成都站", result.get(0).path("poiname").asText());
    }

    @Test
    void failedAroundSearchUsesLocatedCityAndSchemaCompatibleStrictParameters() throws Exception {
        var available = tools();
        available.put("maps_text_search", new FunctionTool("maps_text_search", "",
                schema("keywords", "city", "citylimit", "sortrule", "offset", "types")));
        var calls = new ArrayList<String>();
        NavigationToolFacade facade = new NavigationToolFacade(available, (name, args) -> {
            calls.add(name);
            if (name.equals("maps_regeocode")) return "{\"city\":\"成都市\"}";
            if (name.equals("maps_around_search")) throw new ToolFailure("unavailable");
            assertEquals("maps_text_search", name);
            assertTrue(args.contains("\"city\":\"成都市\""));
            assertTrue(args.contains("\"citylimit\":\"true\""));
            assertTrue(args.contains("\"sortrule\":\"distance\""));
            assertTrue(args.contains("\"offset\":\"25\""));
            assertTrue(args.contains("\"types\":\"150200\""));
            return "{\"pois\":[{\"name\":\"成都站\",\"location\":\"104.08,30.69\"}]}";
        });
        var result = JSON.readTree(facade.resolve("""
                {"destinations":["火车站"],"location":"104.06,30.65"}
                """)).path("destinations").get(0).path("candidates");
        assertEquals(1, result.size());
        assertEquals(List.of("maps_regeocode", "maps_around_search", "maps_text_search"), calls);
    }

    private static Map<String, FunctionTool> toolsWithDetail() {
        var advertised = tools();
        advertised.put("maps_search_detail", new FunctionTool("maps_search_detail", "", schema("id")));
        return advertised;
    }

    private static Map<String, FunctionTool> tools() {
        Map<String, FunctionTool> tools = new LinkedHashMap<>();
        tools.put("maps_text_search", new FunctionTool("maps_text_search", "", schema("keywords", "city")));
        tools.put("maps_around_search", new FunctionTool("maps_around_search", "",
                schema("keywords", "location", "radius")));
        tools.put("maps_regeocode", new FunctionTool("maps_regeocode", "", schema("location")));
        tools.put("maps_geo", new FunctionTool("maps_geo", "", schema("address", "city")));
        return tools;
    }

    private static String schema(String... names) {
        StringBuilder out = new StringBuilder("{\"type\":\"object\",\"properties\":{");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) out.append(',');
            out.append('"').append(names[i]).append("\":{\"type\":\"string\"}");
        }
        return out.append("}}").toString();
    }
}
