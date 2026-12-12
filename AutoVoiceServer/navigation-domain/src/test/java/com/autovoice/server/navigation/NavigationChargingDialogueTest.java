package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.ChargingPlanningKernel.*;
import com.autovoice.server.navigation.NavigationChargingSource.Prepared;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual policy/kernel with controlled external observations; no real vehicle/charger acceptance. */
class NavigationChargingDialogueTest {
    final AtomicLong now=new AtomicLong(Instant.parse("2026-12-03T00:00:00Z").toEpochMilli());
    final Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return Instant.ofEpochMilli(now.get());}};
    final SessionContext context=new SessionContext("public-energy","zh-CN",Map.of(BusinessDialogue.ORDERED_TRIP_CAPABILITY,true),"device","",1,1,Long.MAX_VALUE);
    Request request=new Request(Mode.CHARGE_AND_REST,new BigDecimal("20"),15,StopOrder.CHARGE_THEN_REST);
    boolean synthetic,available=true,supportsFailure,revisionFailure;long duration=30000;int reads,prepares,ordinary,revisions;
    Prepared prepared;CompletableFuture<Prepared> refreshed;
    final NavigationChargingSource source=new NavigationChargingSource(){
        public boolean supports(String text){if(supportsFailure)throw new IllegalStateException("source unavailable");return text!=null && text.contains("充电");}
        public CompletableFuture<Prepared> prepare(SessionContext c,String t){prepares++;assertEquals("device",c.owner());return CompletableFuture.completedFuture(initial());}
        public CompletableFuture<Prepared> current(SessionContext c,Request original){reads++;assertEquals("device",c.owner());return refreshed==null?CompletableFuture.completedFuture(initial()):refreshed;}
        public CompletableFuture<Prepared> revise(SessionContext c,Request original,String text){revisions++;assertEquals(request,original);if(revisionFailure)throw new IllegalStateException("outage");return CompletableFuture.completedFuture(prepared);}
    };
    final NavigationBusinessPolicy policy=new NavigationBusinessPolicy(a->{ordinary++;return CompletableFuture.completedFuture(Reply.ofText("ordinary"));},NavigationAttributeSource.UNAVAILABLE,source,clock);
    <T> Fact<T> fact(T value,String unit){return new Fact<>(value,unit,"controlled-source",clock.instant().minusSeconds(1),clock.instant().plusMillis(duration),"vehicle-v1","route-v1",synthetic);}
    Fact<BigDecimal> number(String v,String unit){return fact(new BigDecimal(v),unit);}
    Stop charge(int n){return new Stop(fact(new Place("charge"+n,"公开充电站"+n,39.9+n*.001,116.4,"GCJ02"),"place"),StopType.CHARGE,
        fact("CCS2","connector"),number("100","kW"),fact(true,"boolean"),fact(available,"boolean"),number("15000","Wh"),null,null);}
    Stop rest(){return new Stop(fact(new Place("rest","公开休息区",39.88,116.38,"WGS84"),"place"),StopType.REST,null,null,null,null,null,fact(true,"boolean"),fact(15,"minutes"));}
    Snapshot snapshot(){return new Snapshot("input-v1","vehicle-v1","route-v1",Set.of("controlled-source"),
        fact(new Place("destination","北京南站",39.865,116.379,"GCJ02"),"place"),fact("remaining-route","route"),
        new Vehicle(number("50000","Wh"),number("50","percent"),fact("CCS2","connector"),number("100","kW")),
        List.of(option(1),option(2)));}
    Option option(int n){return new Option("option"+n,List.of(charge(n),rest()),List.of(number("20000","Wh"),number("5000","Wh"),number("5000","Wh")));}
    Prepared initial(){return prepared==null?new Prepared(request,snapshot()):prepared;}
    Snapshot options(Snapshot s,List<Option> options){return new Snapshot(s.inputVersion(),s.vehicleVersion(),s.routeVersion(),s.allowedSources(),s.destination(),s.remainingRoute(),s.vehicle(),options);}
    BusinessDomainPolicy.Decision offer(SessionContext c){return policy.prepare(new BusinessDomainPolicy.Input(c,"去北京南站先充电再休息",Map.of(),null),(ctx,t)->{throw new AssertionError("No ordinary fallback");}).join().orElseThrow();}
    BusinessDomainPolicy.Decision offer(){return offer(context);}
    DialogueEvent select(BusinessDomainPolicy.Decision d,int index){var s=(DialogueProposal.Select)d.directive();return new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,"task",1,null,"e",s.candidateSetId(),s.candidates().get(index).candidateId(),null,null,null,null);}
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> choose(BusinessDomainPolicy.Decision d){return policy.event(new BusinessDomainPolicy.Input(context,"",d.slots(),d.directive()),select(d,1));}
    void rejected(BusinessDomainPolicy.Decision d){
        assertTrue(d.directive() instanceof DialogueProposal.Error||d.directive() instanceof DialogueProposal.AskInfo);
        if(d.directive() instanceof DialogueProposal.AskInfo) {
            assertTrue(d.slots().containsKey("charging.request"));
            assertFalse(d.slots().keySet().stream().anyMatch(k->k.startsWith("charging.proof.")||k.startsWith("charging.option.")));
        }
    }
    @Test void actualPolicyDisplaysOrderedChargingAndRestAssumptionsBeforeSelection(){
        assertTrue(policy.accepts("去北京南站先充电再休息"));var d=offer();var s=assertInstanceOf(DialogueProposal.Select.class,d.directive());
        assertEquals(DialogueProposal.Completion.RETURN_TO_CLOUD,s.completion());assertEquals(2,s.candidates().size());
        var c=s.candidates().get(1).command();assertEquals("NAVIGATE_TRIP",c.type());assertEquals(List.of("公开充电站2","公开休息区"),c.waypoints().stream().map(DialogueProposal.Destination::label).toList());
        assertTrue(s.prompt().contains("15"));assertTrue(s.prompt().contains("20"));assertTrue(s.prompt().contains("预计"));assertTrue(s.prompt().contains("假设"));assertEquals(0,reads);assertEquals(0,ordinary);
    }
    @Test void secondSelectionWaitsForFreshInputsAndAuthorizesOnlyExactOrderedCommand(){
        var d=offer();refreshed=new CompletableFuture<>();var pending=choose(d);assertFalse(pending.isDone());assertEquals(1,reads);
        refreshed.complete(initial());var x=assertInstanceOf(DialogueProposal.Execute.class,pending.join().orElseThrow().directive());assertEquals(((DialogueProposal.Select)d.directive()).candidates().get(1).command(),x.command());
    }
    @Test void h02AndH03ModesUseTheSameProductionKernelAndExplicitSelection(){
        for(Mode mode:List.of(Mode.ALONG_ROUTE_COMPATIBLE,Mode.ARRIVAL_SOC)) {
            request=new Request(mode,mode==Mode.ARRIVAL_SOC?new BigDecimal("20"):null,null,null);
            var d=offer();assertInstanceOf(DialogueProposal.Select.class,d.directive());assertInstanceOf(DialogueProposal.Execute.class,choose(d).join().orElseThrow().directive());
        }
    }
    @Test void unavailableAndUnknownChargerAvailabilityCannotOfferExecution(){
        available=false;rejected(offer());available=true;
        var s=snapshot();var stop=charge(1);var unknown=new Stop(stop.place(),stop.type(),stop.connector(),stop.powerKw(),stop.alongRoute(),null,stop.chargeWh(),null,null);
        prepared=new Prepared(request,options(s,List.of(new Option("unknown",List.of(unknown,rest()),option(1).segmentWh()))));rejected(offer());
    }
    @Test void syntheticFactsCannotOfferOrRevalidateExecution(){synthetic=true;rejected(offer());synthetic=false;var d=offer();synthetic=true;rejected(choose(d).join().orElseThrow());}
    @Test void exactDeadlineAndAsyncCompletionAfterExpiryAreRejected(){duration=0;rejected(offer());duration=30000;var d=offer();refreshed=new CompletableFuture<>();var pending=choose(d);now.addAndGet(30000);refreshed.complete(initial());rejected(pending.join().orElseThrow());}
    @Test void newEvidenceCannotExtendOriginalOfferDeadline(){var d=offer();now.addAndGet(1000);var next=choose(d).join().orElseThrow();assertEquals(d.validUntilMs(),next.validUntilMs());}
    @Test void changedRequestCannotReuseOldConditions(){var d=offer();refreshed=CompletableFuture.completedFuture(new Prepared(new Request(Mode.ARRIVAL_SOC,new BigDecimal("1"),null,null),snapshot()));rejected(choose(d).join().orElseThrow());}
    @Test void changedChargingAmountRequiresNewConfirmationEvenWhenStillFeasible(){
        var d=offer();var s=snapshot();var c=charge(2);var changed=new Stop(c.place(),c.type(),c.connector(),c.powerKw(),c.alongRoute(),c.available(),number("16000","Wh"),null,null);
        prepared=new Prepared(request,options(s,List.of(option(1),new Option("option2",List.of(changed,rest()),option(2).segmentWh()))));rejected(choose(d).join().orElseThrow());
    }
    @Test void changedPlaceOrOrderCannotReuseOriginalCommand(){
        var d=offer();var s=snapshot();var reversed=new Option("option2",List.of(rest(),charge(2)),option(2).segmentWh());prepared=new Prepared(request,options(s,List.of(option(1),reversed)));rejected(choose(d).join().orElseThrow());
    }
    @Test void changedVehicleOrRouteVersionRequiresNewConfirmation(){var d=offer();var s=snapshot();prepared=new Prepared(request,new Snapshot(s.inputVersion(),"vehicle-v2",s.routeVersion(),s.allowedSources(),s.destination(),s.remainingRoute(),s.vehicle(),s.options()));rejected(choose(d).join().orElseThrow());}
    @Test void providerFailureDoesNotFallThroughToOrdinarySearch(){var d=offer();refreshed=CompletableFuture.failedFuture(new IllegalStateException("source outage"));rejected(choose(d).join().orElseThrow());assertEquals(0,ordinary);supportsFailure=true;rejected(offer());}
    @Test void absentAuthenticatedOwnerOrTripCapabilityDoesNotReadSource(){rejected(offer(new SessionContext("anonymous","zh-CN",Map.of(BusinessDialogue.ORDERED_TRIP_CAPABILITY,true))));rejected(offer(context.withAttr(BusinessDialogue.ORDERED_TRIP_CAPABILITY,false)));assertEquals(0,prepares);}
    @Test void foreignOwnerOrSessionCannotReadSelectedEvidence(){var d=offer();var other=new SessionContext("other","zh-CN",context.attrs(),"foreign","",1,1,Long.MAX_VALUE);rejected(policy.event(new BusinessDomainPolicy.Input(other,"",d.slots(),d.directive()),select(d,1)).join().orElseThrow());assertEquals(0,reads);}
    @Test void wrongCandidateSetDoesNotReadSource(){var d=offer();var e=select(d,1);var wrong=new DialogueEvent(e.sessionId(),e.eventId(),e.event(),e.businessTaskId(),e.baseRevision(),null,e.expectationId(),"wrong",e.candidateId(),null,null,null,null);assertTrue(policy.event(new BusinessDomainPolicy.Input(context,"",d.slots(),d.directive()),wrong).join().isEmpty());assertEquals(0,reads);}
    @Test void cancellationPropagatesToPendingSourceRead(){var d=offer();refreshed=new CompletableFuture<>();var pending=choose(d);pending.cancel(true);assertTrue(refreshed.isCancelled());}
    @Test void missingAndDuplicateItineraryInputsCannotOfferExecution(){prepared=new Prepared(request,null);rejected(offer());var s=snapshot();prepared=new Prepared(request,options(s,List.of(new Option("duplicate",List.of(charge(1),charge(1)),option(1).segmentWh()))));rejected(offer());}
    @Test void unavailableDefaultKeepsExistingReadOnlyRouting(){var p=new NavigationBusinessPolicy(a->{throw new AssertionError("No ordinary search");});assertFalse(p.accepts("先充电再休息"));}
    @Test void deletingRestUsesOriginalConditionsAndCreatesANewOrderedOffer(){
        var d=offer();var s=snapshot();prepared=new Prepared(new Request(Mode.ARRIVAL_SOC,new BigDecimal("20"),null,null),options(s,List.of(
            new Option("charge-only",List.of(charge(1)),List.of(number("20000","Wh"),number("10000","Wh"))))));
        var next=policy.prepare(new BusinessDomainPolicy.Input(context,"删掉休息点",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        var selection=assertInstanceOf(DialogueProposal.Select.class,next.directive());assertEquals(1,selection.candidates().getFirst().command().waypoints().size());
        assertEquals(1,revisions);assertEquals(0,ordinary);assertEquals(0,reads);
    }
    @Test void unsupportedRevisionCannotDropOriginalChargingConstraints(){
        var d=offer();prepared=null;
        var next=policy.prepare(new BusinessDomainPolicy.Input(context,"改成便宜一点的",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        rejected(next);assertEquals(1,revisions);assertEquals(0,ordinary);
    }
    @Test void explicitCancelDoesNotReinterpretOrReadChargingSource(){
        var d=offer();var result=policy.prepare(new BusinessDomainPolicy.Input(context,"取消补能",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.Result.class,result.directive());assertEquals(0,revisions);assertEquals(0,reads);assertEquals(0,ordinary);
    }
    @Test void failedRevalidationKeepsNonExecutableDraftForRevisionInsteadOfDiscardingConditions(){
        var d=offer();available=false;var rejected=choose(d).join().orElseThrow();
        var ask=assertInstanceOf(DialogueProposal.AskInfo.class,rejected.directive());assertTrue(ask.prompt().contains("公开充电站2"));
        assertTrue(rejected.slots().containsKey("charging.request"));assertFalse(rejected.slots().keySet().stream().anyMatch(k->k.startsWith("charging.proof.")||k.startsWith("charging.option.")));
        available=true;prepared=initial();var next=policy.prepare(new BusinessDomainPolicy.Input(context,"换一家",rejected.slots(),ask),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.Select.class,next.directive());assertEquals(1,revisions);assertNotEquals(((DialogueProposal.Select)d.directive()).candidateSetId(),((DialogueProposal.Select)next.directive()).candidateSetId());
    }
    @Test void synchronousRevisionFailureAlsoRetainsReadOnlyConditions(){
        var d=offer();revisionFailure=true;var next=policy.prepare(new BusinessDomainPolicy.Input(context,"换一家",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.AskInfo.class,next.directive());rejected(next);assertEquals(0,ordinary);
    }
}
