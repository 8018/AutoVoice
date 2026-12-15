package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationTraceTest {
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
