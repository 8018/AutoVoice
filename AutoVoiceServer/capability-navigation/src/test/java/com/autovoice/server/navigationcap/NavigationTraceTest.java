package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationTraceTest {
    @Test void summarizesRepeatedChecksAndKeepsSearchAndFinalResultsSeparate() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id,event)->events.add(event),"turn","");
        for (int stop=0;stop<2;stop++) {
            var names = java.util.stream.IntStream.range(0,20).mapToObj(i -> "测试门店"+i).toList();
            trace.query(stop,"maps_text_search","{}",10,"ok",20,names);
            for (String phase: List.of("detail","place"))
                for (String name:names.subList(2-stop,20))
                    trace.candidate(stop,phase,name,"place_identity_mismatch");
            trace.stop(stop,"resolved",names.subList(0,2-stop));
            assertEquals(Map.of("place_identity_mismatch",18+stop),events.getLast().payload().get("rejected"));
            assertEquals(2-stop,((List<?>)events.getLast().payload().get("selected")).size());
        }
        trace.finish("resolved",123);
        assertEquals(5,events.size());
        assertEquals(20,((List<?>)events.getFirst().payload().get("results")).size());
        assertFalse(events.toString().contains("测试门店"));
    }

    @Test void selectedNamesakeDoesNotHideAnotherBranchRejection() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id,event)->events.add(event),"turn","");
        trace.query(0,"maps_text_search","{}",1,"ok",2,List.of("同名店","同名店"));
        trace.candidate(0,"detail","同名店","category_mismatch");
        trace.stop(0,"resolved",List.of("同名店"));
        assertEquals(Map.of("category_mismatch",1),events.getLast().payload().get("rejected"));
    }

    @Test void exactNamesAreSeparateFromPublicTelemetryEvenWithPunctuationAndNumbers() {
        var labels = new HashMap<String,String>();
        var events = new ArrayList<TelemetryEvent>();
        var recorder = new com.autovoice.server.contracts.telemetry.TelemetryRecorder() {
            public void record(String id, TelemetryEvent event) { events.add(event); }
            public void recordNavigation(String id, TelemetryEvent event, Map<String,String> places) {
                labels.putAll(places);
                record(id,event);
            }
        };
        var trace = NavigationTrace.create(recorder,"turn","");
        String name = "A&B·广场（1号楼/2F）";
        trace.arguments("bound","{\"destinations\":[\""+name+"\"],\"location\":\"115.4,38.8\"}");
        trace.query(0,"maps_text_search","{\"keywords\":\""+name+"\",\"key\":\"private-key\"}",1,"ok",2,
                List.of(name,"示例店+东门"));
        trace.query(0,"maps_search_detail","{\"id\":\"private-id\"}",1,"ok",1,List.of(name));
        trace.stop(0,"resolved",List.of(name));
        trace.finish("resolved",189);
        assertEquals(Set.of(name,"示例店+东门"),new HashSet<>(labels.values()));
        assertEquals(name,labels.get("v1"));
        assertFalse(events.toString().contains(name));
        assertFalse(events.toString().contains("private-"));
    }

    @Test void unknownNamesStayOpaqueEvenWhenTheyLookLikePublicFacilities() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id,event)->events.add(event),"turn","");
        trace.arguments("model", "{\"destinations\":[\"我的私人公园\",\"秘密基地博物馆\"],\"city\":\"内部秘密市\"}");
        String rendered=events.toString();
        for (String text:List.of("我的私人公园","秘密基地博物馆","内部秘密市")) assertFalse(rendered.contains(text));
        assertTrue(rendered.contains("redacted=true"));
    }

    @Test void adaptedStringParametersAndQueryAliasRemainDiagnosable() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id,event)->events.add(event),"turn","");
        trace.query(0,"maps_text_search","{\"query\":\"北京南站\",\"radius\":\"50000\",\"offset\":\"25\",\"citylimit\":\"true\"}",5,"ok",1);
        var payload=events.getFirst().payload();
        assertEquals(50000L,payload.get("radius"));
        assertEquals(25L,payload.get("offset"));
        assertEquals(true,payload.get("citylimit"));
        assertTrue(payload.get("query").toString().contains("北京南站"));
    }
    @Test void recordsTypedPublicArgumentsButNeverSpeechCoordinatesSecretsOrPrivateAddresses() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id, event) -> events.add(event), "turn", "去北京南站");
        trace.arguments("model", """
            {"destinations":["北京南站","我家幸福路123号2单元301室"],"location":"116.123456,39.123456",
             "constraints":[{"category":"火车站"},{"alias":"家","brand":"secret-credential"}],
             "token":"secret-token","unknown":{"text":"原始私人语音"}}
            """);
        trace.query(1, "maps_geo", "{\"address\":\"幸福路123号2单元301室\",\"key\":\"secret-key\"}", 12, "ok", 1);
        String rendered = events.toString();
        assertTrue(rendered.contains("北京南站"));
        assertTrue(rendered.contains("火车站"));
        for (String forbidden : List.of("幸福路", "301室", "116.123456", "secret-", "私人语音", "去北京南站"))
            assertFalse(rendered.contains(forbidden), forbidden);
        assertTrue(rendered.contains("matchedInput=true"));
        assertTrue(rendered.contains("redacted=true"));
    }

    @Test void boundsEventsAndKeepsReferencesRequestLocalAndSinkFailureHarmless() {
        List<TelemetryEvent> events = new ArrayList<>();
        var trace = NavigationTrace.create((id, event) -> events.add(event), "turn", "");
        for (int i=0;i<500;i++) trace.candidate(0,"direct","北京南站","category_mismatch");
        assertTrue(events.size() <= 201);
        assertEquals("navigation_trace_truncated", events.getLast().stage());
        var broken = NavigationTrace.create((id,event) -> { throw new IllegalStateException("sink"); },"turn", "");
        assertDoesNotThrow(() -> broken.arguments("model", "{\"destinations\":[\"北京南站\"]}"));
        assertDoesNotThrow(() -> broken.arguments("model", "not json with secret"));
        var other = NavigationTrace.create((id,event)->{},"other", "");
        assertNotEquals(trace.callId(), other.callId());
    }
}
