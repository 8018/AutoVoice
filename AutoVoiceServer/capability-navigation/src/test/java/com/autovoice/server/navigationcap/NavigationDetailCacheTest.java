package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/** Actual facade calls, with only upstream map and clock replaced. No billed requests. */
class NavigationDetailCacheTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String QUERY="""
        {"destinations":["博物馆"],"city":"北京","constraints":[{"category":"博物馆"}],"limit":1}
        """;
    private static final class Fixture {
        final AtomicLong clock=new AtomicLong();
        final AtomicInteger detailCalls=new AtomicInteger();
        String id="p1", city="北京市", address="公开路1号", detail="";
        boolean fail;
        final NavigationToolFacade facade=new NavigationToolFacade(tools(),(tool,args)-> {
            if(tool.equals("maps_text_search")) return "{\"pois\":[{\"id\":\""+id+"\",\"name\":\"公共博物馆\",\"address\":\""+address+"\",\"city\":\""+city+"\"}]}";
            assertEquals("maps_search_detail",tool);
            detailCalls.incrementAndGet();
            if(fail) throw new ToolFailure("unavailable");
            return detail.isEmpty()?"{\"pois\":[{\"id\":\""+id+"\",\"name\":\"公共博物馆\",\"city\":\""+city+"\",\"type\":\"科教文化服务;博物馆\",\"location\":\"116.4,39.9\"}]}":detail;
        },clock::get,ms->clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms)));
        String resolve(){return facade.resolve(QUERY);}
    }
    @Test void repeatedPublicPoiReusesStaticDetailsAcrossInvocationForks() throws Exception {
        var f=new Fixture();var first=JSON.readTree(f.resolve());var second=JSON.readTree(f.resolve());
        assertEquals(1,first.path("destinations").get(0).path("candidates").size());
        assertEquals(first,second,"cache hit must retain original evidence timestamp");
        assertEquals(1,f.detailCalls.get());
    }
    @Test void expiresAtFiveMinutesWithoutRefreshingAgeOnHit() {
        var f=new Fixture();f.resolve();long inserted=f.clock.get();
        f.clock.set(inserted+TimeUnit.MINUTES.toNanos(5)-1);f.resolve();assertEquals(1,f.detailCalls.get());
        f.clock.set(inserted+TimeUnit.MINUTES.toNanos(5));f.resolve();assertEquals(2,f.detailCalls.get());
    }
    @Test void failedAndWrongIdentityResponsesAreNeverCached() {
        var f=new Fixture();f.fail=true;f.resolve();f.fail=false;f.resolve();f.resolve();assertEquals(2,f.detailCalls.get());
        var wrong=new Fixture();wrong.detail="{\"pois\":[{\"id\":\"different\",\"location\":\"116.4,39.9\"}]}";
        wrong.resolve();wrong.detail="";wrong.resolve();wrong.resolve();assertEquals(2,wrong.detailCalls.get());
    }
    @Test void changingPoiOrFallbackAddressDoesNotReuseAnotherIdentity() {
        var f=new Fixture();f.resolve();f.id="p2";f.resolve();f.address="公开路2号";f.resolve();assertEquals(3,f.detailCalls.get());
    }
    @Test void registryFacadeReplacementDoesNotReuseOldProviderDetails() {
        var a=new Fixture();var b=new Fixture();a.resolve();b.resolve();assertEquals(1,a.detailCalls.get());assertEquals(1,b.detailCalls.get());
    }
    @Test void staticCacheDoesNotClaimLiveOpeningConditions() throws Exception {
        var f=new Fixture();f.resolve();
        var result=JSON.readTree(f.facade.resolve(QUERY.replace("\"category\":\"博物馆\"","\"category\":\"博物馆\",\"openNow\":true")));
        assertTrue(result.path("blocked").asBoolean());assertEquals(1,f.detailCalls.get());
    }
    @Test void boundedCacheEvictsOldestEntry() {
        var f=new Fixture();for(int i=0;i<129;i++){f.id="p"+i;f.resolve();}
        f.id="p0";f.resolve();assertEquals(130,f.detailCalls.get());
    }
    private static Map<String,FunctionTool> tools(){
        var tools=new LinkedHashMap<String,FunctionTool>();
        for(String name:List.of("maps_text_search","maps_search_detail","maps_geo"))tools.put(name,new FunctionTool(name,"","{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"id\":{\"type\":\"string\"}}}"));
        return tools;
    }
}
