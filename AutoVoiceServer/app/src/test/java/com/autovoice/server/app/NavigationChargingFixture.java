package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.*;
import com.autovoice.server.navigationmodel.*;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import com.autovoice.server.navigationmodel.NavigationChargingSource.Prepared;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Controlled evidence fixture for negotiated turns. */
class NavigationChargingFixture {
    final AgentExecutionRuntime runtime=new AgentExecutionRuntime();final McpSkillRegistry registry=mock(McpSkillRegistry.class);
    final Request request=new Request(Mode.ARRIVAL_SOC,new BigDecimal("20"),null,null);
    final Instant now=Instant.now();final Prepared original=new Prepared(request,snapshot());Prepared prepared=original;
    final CompletableFuture<Prepared> current=new CompletableFuture<>();int reads,prepares;boolean routingFailure;
    final NavigationChargingSource source=new NavigationChargingSource(){
        public boolean supports(String text){if(routingFailure)throw new IllegalStateException("source outage");return text!=null&&text.contains("充电");}
        public CompletableFuture<Prepared> prepare(SessionContext c,String t){assertEquals("device",c.owner());prepares++;return CompletableFuture.completedFuture(prepared);}
        public CompletableFuture<Prepared> current(SessionContext c,Request r){assertEquals("device",c.owner());assertEquals(request,r);reads++;return current;}
        public CompletableFuture<Prepared> revise(SessionContext c,Request original,String text){assertEquals(request,original);return CompletableFuture.completedFuture(prepared);}
    };
    final SessionContext context=new SessionContext("public-charge","zh-CN",Map.of(),"device","",1,1,Long.MAX_VALUE);
    void close(){runtime.close();}
    <T> Fact<T> fact(T value,String unit){return new Fact<>(value,unit,"controlled-provider",now.minusSeconds(1),now.plusSeconds(60),"vehicle-v1","route-v1",false);}
    Fact<BigDecimal> n(String value,String unit){return fact(new BigDecimal(value),unit);}
    Snapshot snapshot(){
        var options=new ArrayList<Option>();
        for(int i=1;i<=2;i++){
            var stop=new Stop(fact(new Place("station"+i,"公开充电站"+i,39.9+i*.001,116.4,"GCJ02"),"place"),StopType.CHARGE,
                fact("CCS2","connector"),n("100","kW"),fact(true,"boolean"),fact(true,"boolean"),n("15000","Wh"),null,null);
            options.add(new Option("option"+i,List.of(stop),List.of(n("20000","Wh"),n("10000","Wh"))));
        }
        return new Snapshot("input-v1","vehicle-v1","route-v1",Set.of("controlled-provider"),fact(new Place("dest","北京南站",39.865,116.379,"GCJ02"),"place"),
            fact("remaining-route","route"),new Vehicle(n("50000","Wh"),n("50","percent"),fact("CCS2","connector"),n("100","kW")),options);
    }
}
