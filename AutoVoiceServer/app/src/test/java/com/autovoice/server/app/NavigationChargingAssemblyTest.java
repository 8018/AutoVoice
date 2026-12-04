package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.*;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import com.autovoice.server.navigation.NavigationChargingSource.Prepared;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Production bean assembly, policy, kernel and business state; controlled source, not real telemetry. */
class NavigationChargingAssemblyTest {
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
    final BusinessDialogue service=new BusinessBackendConfig().businessDialogue(true,registry,runtime,NavigationAttributeSource.UNAVAILABLE,source);
    final SessionContext context=service.connect(new SessionContext("public-charge","zh-CN",Map.of(BusinessDialogue.ORDERED_TRIP_CAPABILITY,true),"device","",1,1,Long.MAX_VALUE),"connection");
    @AfterEach void close(){runtime.close();}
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
    DialogueProposal offer(){var p=service.complete(context,"去北京南站先充电，到达至少20%",(c,t)->{throw new AssertionError("No legacy fallback");}).join().dialogue();
        assertNotNull(p);assertInstanceOf(DialogueProposal.Select.class,p.directive());assertTrue(service.stage(context,p));adopt(p,"adopt");return p;}
    void adopt(DialogueProposal p,String id){assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,new DialogueEvent(context.sessionId(),id,DialogueEvent.Type.ADOPT_PROPOSAL,p.businessTaskId(),p.baseRevision(),p.proposalId(),null,null,null,null,null,null,null)).join().receipt().status());}
    DialogueEvent choose(DialogueProposal p){var s=(DialogueProposal.Select)p.directive();return new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),s.candidateSetId(),s.candidates().get(1).candidateId(),null,null,null,null);}
    void cancel(DialogueProposal p){service.event(context,new DialogueEvent(context.sessionId(),"close",DialogueEvent.Type.CLOSE,p.businessTaskId(),p.nextRevision(),null,null,null,null,null,"cancelled",null,null)).join();}
    @Test void actualAssemblyWaitsForRevalidationAndEmitsExactSecondOrderedTripOnce(){var p=offer();var pending=service.event(context,choose(p));assertFalse(pending.isDone());assertEquals(1,reads);current.complete(original);
        var response=pending.join();var cmd=((DialogueProposal.Execute)response.proposal().directive()).command();assertEquals("NAVIGATE_TRIP",cmd.type());assertEquals("公开充电站2",cmd.waypoints().getFirst().label());
        assertEquals(((DialogueProposal.Select)p.directive()).candidates().get(1).command(),cmd);assertTrue(service.stage(context,response.proposal()));assertEquals(response,service.event(context,choose(p)).join());assertEquals(1,reads);verifyNoInteractions(registry);}
    @Test void spokenSecondChoiceUsesSameReadAndCommand(){var p=offer();var next=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var pending=service.complete(next,"第二个",(c,t)->{throw new AssertionError("No model selection");});assertFalse(pending.isDone());current.complete(original);
        assertEquals(((DialogueProposal.Select)p.directive()).candidates().get(1).command(),((DialogueProposal.Execute)pending.join().dialogue().directive()).command());assertEquals(1,reads);}
    @Test void cancelWhileReadingRetiresLateExecution(){var p=offer();var pending=service.event(context,choose(p));cancel(p);current.complete(original);assertNull(pending.join().proposal());}
    @Test void reconnectRetiresOldReadAndCannotInheritCapability(){var p=offer();var pending=service.event(context,choose(p));service.connect(new SessionContext(context.sessionId(),"zh-CN",Map.of(),"device","",1,1,Long.MAX_VALUE),"replacement");current.complete(original);assertNull(pending.join().proposal());}
    @Test void currentSourceFailureKeepsNonExecutableDraftForRevision(){var p=offer();var pending=service.event(context,choose(p));current.completeExceptionally(new IllegalStateException("outage"));
        var proposal=pending.join().proposal();var ask=assertInstanceOf(DialogueProposal.AskInfo.class,proposal.directive());assertTrue(ask.prompt().contains("公开充电站2"));assertTrue(service.stage(context,proposal));
    }
    @Test void cancellationBeforeSelectionDoesNotReadSource(){var p=offer();cancel(p);assertEquals(0,reads);assertFalse(current.isDone());}
    @Test void unsupportedClientCannotReadOrReceiveTripOffer(){var reply=service.complete(context.withAttr(BusinessDialogue.ORDERED_TRIP_CAPABILITY,false),"先充电再去北京南站",(c,t)->{throw new AssertionError("No fallback");}).join();assertInstanceOf(DialogueProposal.Error.class,reply.dialogue().directive());assertEquals(0,prepares);}
    @Test void routingFailureCannotDropChargingConditions(){routingFailure=true;var reply=service.complete(context,"先充电再去北京南站",(c,t)->{throw new AssertionError("No fallback");}).join();assertInstanceOf(DialogueProposal.Error.class,reply.dialogue().directive());verifyNoInteractions(registry);}
    @Test void revisedConditionsInvalidatePreviousChoiceBeforeReading(){var p=offer();prepared=new Prepared(new Request(Mode.ARRIVAL_SOC,new BigDecimal("10"),null,null),snapshot());
        var next=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var q=service.complete(next,"改成充电后到达至少10%",(c,t)->{throw new AssertionError("No fallback");}).join().dialogue();assertNotNull(q);assertTrue(service.stage(context,q));adopt(q,"adopt-next");
        assertNotEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,choose(p)).join().receipt().status());assertEquals(0,reads);}
    @Test void actualFactoryInjectsChargingSourceAndDisabledModeDoesNotInitializeIt() throws Exception {
        var m=BusinessBackendConfig.class.getMethod("businessDialogue",boolean.class,McpSkillRegistry.class,AgentExecutionRuntime.class,NavigationAttributeSource.class,NavigationChargingSource.class);
        assertTrue(m.isAnnotationPresent(org.springframework.context.annotation.Bean.class));assertSame(BusinessDialogue.NONE,new BusinessBackendConfig().businessDialogue(false,registry,runtime,NavigationAttributeSource.UNAVAILABLE,source));assertEquals(0,prepares);
    }
}
