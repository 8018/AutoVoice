package com.autovoice.server.navigation;

import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production policy/verifier, controlled provider observations; not real supplier acceptance. */
class NavigationAttributeDialogueTest {
    final AtomicLong now=new AtomicLong(Instant.parse("2026-12-02T00:00:00Z").toEpochMilli());
    final Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId z){return this;} public Instant instant(){return Instant.ofEpochMilli(now.get());}};
    final Query query=new Query("咖啡厅","北京","","咖啡厅","","",true);
    final SessionContext context=new SessionContext("public-session","zh-CN",Map.of(),"test-device","",1,1,Long.MAX_VALUE);
    Snapshot initial=snapshot("v1",Truth.TRUE,false,116.3975);
    CompletableFuture<Snapshot> refreshed=CompletableFuture.completedFuture(initial);
    int prepares,reads,legacyReads,revisions;boolean revisionFailure;Snapshot revised;
    SessionContext readContext;
    final NavigationAttributeSource source=new NavigationAttributeSource() {
        public boolean supports(String transcript){return transcript!=null && transcript.contains("营业");}
        public CompletableFuture<Snapshot> prepare(SessionContext c,String t){prepares++;readContext=c;return CompletableFuture.completedFuture(initial);}
        public CompletableFuture<Snapshot> current(SessionContext c,Query q){reads++;readContext=c;assertEquals(query,q);return refreshed;}
        public CompletableFuture<Snapshot> revise(SessionContext c,Query original,String text){revisions++;readContext=c;assertEquals(query,original);if(revisionFailure)throw new IllegalStateException("revision outage");return CompletableFuture.completedFuture(revised);}
    };
    final NavigationBusinessPolicy policy=new NavigationBusinessPolicy(args->{legacyReads++;return CompletableFuture.completedFuture(Reply.ofText("旧搜索"));},source,clock);
    Evidence fact(String id,String field,Truth truth,boolean synthetic) {return new Evidence(id,field,"",truth,Kind.OBSERVATION,"controlled-test-provider",clock.instant(),clock.instant().plusSeconds(30),"source-v1","Asia/Shanghai",synthetic);}
    Snapshot snapshot(String version,Truth truth,boolean synthetic,double lon) {
        var places=new ArrayList<Place>();
        for(int index=1;index<=2;index++) {
            var id="public-poi-"+index;
            places.add(new Place(id,"公开咖啡测试点"+index,39.9087,lon+index*0.0001,"GCJ02","咖啡厅","",
                fact(id,"identity",Truth.TRUE,synthetic),List.of(fact(id,"openNow",truth,synthetic))));
        }
        return new Snapshot(query,version,Set.of("controlled-test-provider"),places);
    }
    BusinessDomainPolicy.Decision offer() {return policy.prepare(new BusinessDomainPolicy.Input(context,"去现在营业的咖啡厅",Map.of(),null),
        (c,t)->CompletableFuture.completedFuture(Reply.ofText("fallback"))).join().orElseThrow();}
    DialogueEvent select(DialogueProposal.Select offered,int index) {return new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,
        "task",1,null,"expectation",offered.candidateSetId(),offered.candidates().get(index).candidateId(),null,null,null,null);}
    CompletableFuture<Optional<BusinessDomainPolicy.Decision>> choose(BusinessDomainPolicy.Decision offered,int index) {
        return policy.event(new BusinessDomainPolicy.Input(context,"",offered.slots(),offered.directive()),select((DialogueProposal.Select)offered.directive(),index));
    }
    void notExecutable(BusinessDomainPolicy.Decision result) {assertFalse(result.directive() instanceof DialogueProposal.Execute);assertFalse(result.directive() instanceof DialogueProposal.Select);}

    @Test void ellipticalRevisionCarriesOriginalQueryAndNeverFallsThroughToOrdinarySearch() {
        var d=offer();var next=new Query(query.destination(),query.city(),query.brand(),query.category(),query.alias(),"停车场",true);
        var places=initial.places().stream().map(p->{var facts=new ArrayList<>(p.attributes());
            facts.add(new Evidence(p.id(),"feature","停车场",Truth.TRUE,Kind.OBSERVATION,"controlled-test-provider",clock.instant(),clock.instant().plusSeconds(30),"v1","Asia/Shanghai",false));
            return new Place(p.id(),p.name(),p.latitude(),p.longitude(),p.coordinateSystem(),p.category(),p.alias(),p.identity(),facts);}).toList();
        revised=new Snapshot(next,"v2",initial.allowedSources(),places);
        var result=policy.prepare(new BusinessDomainPolicy.Input(context,"还要有停车场",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        var s=assertInstanceOf(DialogueProposal.Select.class,result.directive());assertEquals(DialogueProposal.Completion.RETURN_TO_CLOUD,s.completion());
        assertEquals(1,revisions);assertEquals(0,legacyReads);assertTrue(result.slots().get("attribute.query").contains("\"openNow\":true"));
    }
    @Test void unsupportedEllipticalRevisionRetainsConditionsWithoutAnExecutableCandidate() {
        var d=offer();var result=policy.prepare(new BusinessDomainPolicy.Input(context,"换一个",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.AskInfo.class,result.directive());assertEquals(d.slots().get("attribute.query"),result.slots().get("attribute.query"));
        assertFalse(result.slots().keySet().stream().anyMatch(k->k.startsWith("attribute.poi.")));assertEquals(0,legacyReads);assertEquals(1,revisions);
    }
    @Test void synchronousRevisionFailureCannotEraseOriginalConditions() {
        var d=offer();revisionFailure=true;var result=policy.prepare(new BusinessDomainPolicy.Input(context,"换成便宜点的",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.AskInfo.class,result.directive());assertEquals(d.slots().get("attribute.query"),result.slots().get("attribute.query"));assertEquals(0,legacyReads);
    }
    @Test void foreignRevisionOwnerDoesNotReadOriginalQuerySource() {
        var d=offer();var foreign=new SessionContext("other","zh-CN",Map.of(),"other-device","",1,1,Long.MAX_VALUE);
        var result=policy.prepare(new BusinessDomainPolicy.Input(foreign,"换一个",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.Error.class,result.directive());assertEquals(0,revisions);assertEquals(0,legacyReads);
    }
    @Test void explicitCancelDoesNotReviseOrSearchOriginalAttributeTask() {
        var d=offer();var result=policy.prepare(new BusinessDomainPolicy.Input(context,"取消",d.slots(),d.directive()),(c,t)->{throw new AssertionError("No fallback");}).join().orElseThrow();
        assertInstanceOf(DialogueProposal.Result.class,result.directive());assertEquals(0,revisions);assertEquals(0,legacyReads);
    }

    @Test void actualPolicyRoutesPreparedAttributesWithoutUsingOrdinarySearch() {
        assertTrue(policy.accepts("去现在营业的咖啡厅"));var offered=offer();
        var select=assertInstanceOf(DialogueProposal.Select.class,offered.directive());
        assertEquals(DialogueProposal.Completion.RETURN_TO_CLOUD,select.completion());assertEquals(2,select.candidates().size());
        assertEquals(1,prepares);assertEquals(0,reads);assertEquals(0,legacyReads);assertSame(context,readContext);
        assertEquals(now.get()+30_000,offered.validUntilMs());
    }
    @Test void explicitSecondSelectionWaitsForFreshEvidenceAndKeepsExactCommand() {
        var offered=offer();refreshed=new CompletableFuture<>();var result=choose(offered,1);assertFalse(result.isDone());
        refreshed.complete(snapshot("v2",Truth.TRUE,false,116.3975));
        var execute=assertInstanceOf(DialogueProposal.Execute.class,result.join().orElseThrow().directive());
        assertEquals(((DialogueProposal.Select)offered.directive()).candidates().get(1).command(),execute.command());assertEquals(1,reads);
    }
    @Test void falseOrUnknownConditionsCannotExecute() {
        var offered=offer();for(var truth:List.of(Truth.FALSE,Truth.UNKNOWN)) {
            refreshed=CompletableFuture.completedFuture(snapshot("v2",truth,false,116.3975));notExecutable(choose(offered,0).join().orElseThrow());
        }
    }
    @Test void changedCoordinatesCannotReplaceConfirmedPlace() {
        var offered=offer();refreshed=CompletableFuture.completedFuture(snapshot("v2",Truth.TRUE,false,116.4));notExecutable(choose(offered,0).join().orElseThrow());
    }
    @Test void changedPoiIdentityCannotReuseSameDisplayLabel() {
        var offered=offer();var original=initial.places().get(0);var other=new Place("other",original.name(),original.latitude(),original.longitude(),"GCJ02","咖啡厅","",
            fact("other","identity",Truth.TRUE,false),List.of(fact("other","openNow",Truth.TRUE,false)));
        refreshed=CompletableFuture.completedFuture(new Snapshot(query,"v2",initial.allowedSources(),List.of(other)));notExecutable(choose(offered,0).join().orElseThrow());
    }
    @Test void syntheticEvidenceNeverCreatesExecutableChoice() {initial=snapshot("v1",Truth.TRUE,true,116.3975);notExecutable(offer());}
    @Test void refreshedSyntheticEvidenceCannotExecute() {var offered=offer();refreshed=CompletableFuture.completedFuture(snapshot("v2",Truth.TRUE,true,116.3975));notExecutable(choose(offered,0).join().orElseThrow());}
    @Test void exactEvidenceExpiryIsRejectedAtOfferAndSelection() {
        var offered=offer();now.addAndGet(30_000);notExecutable(offer());notExecutable(choose(offered,0).join().orElseThrow());
    }
    @Test void refreshedEvidenceCannotExtendOriginalOfferDeadline() {
        var offered=offer();now.addAndGet(1000);refreshed=CompletableFuture.completedFuture(snapshot("v2",Truth.TRUE,false,116.3975));
        assertEquals(offered.validUntilMs(),choose(offered,0).join().orElseThrow().validUntilMs());
    }
    @Test void sourceFailureReturnsNonExecutableExplanation() {var offered=offer();refreshed=CompletableFuture.failedFuture(new IllegalStateException("controlled outage"));notExecutable(choose(offered,0).join().orElseThrow());}
    @Test void wrongCandidateSetDoesNotReadEvidence() {
        var offered=offer();var s=(DialogueProposal.Select)offered.directive();var event=select(s,0);
        var wrong=new DialogueEvent(event.sessionId(),"wrong",event.event(),event.businessTaskId(),event.baseRevision(),null,event.expectationId(),"other",event.candidateId(),null,null,null,null);
        var result=policy.event(new BusinessDomainPolicy.Input(context,"",offered.slots(),offered.directive()),wrong).join();
        assertTrue(result.isEmpty() || !(result.get().directive() instanceof DialogueProposal.Execute));assertEquals(0,reads);
    }
    @Test void anotherDeviceOrSessionCannotUseStoredOffer() {
        var offered=offer();for(var c:List.of(new SessionContext("public-session","zh-CN",Map.of(),"another-device","",1,1,Long.MAX_VALUE),
            new SessionContext("other-session","zh-CN",Map.of(),"test-device","",1,1,Long.MAX_VALUE))) {
            var result=policy.event(new BusinessDomainPolicy.Input(c,"",offered.slots(),offered.directive()),select((DialogueProposal.Select)offered.directive(),0)).join();
            assertTrue(result.isEmpty() || !(result.get().directive() instanceof DialogueProposal.Execute));
        }assertEquals(0,reads);
    }
    @Test void duplicatePoiIdentityAndUntrustedIdentityCannotOfferExecution() {
        initial=new Snapshot(query,"v1",initial.allowedSources(),List.of(initial.places().get(0),initial.places().get(0)));notExecutable(offer());
        initial=new Snapshot(query,"v1",Set.of("another-source"),snapshot("v1",Truth.TRUE,false,116.3975).places());notExecutable(offer());
    }
    @Test void unavailableDefaultKeepsLegacyRouting() {
        var ordinary=new NavigationBusinessPolicy(args->CompletableFuture.completedFuture(Reply.ofText("legacy")));
        assertFalse(ordinary.accepts("去现在营业的咖啡厅"));assertTrue(ordinary.accepts("去北京南站"));
    }
    @Test void anonymousSessionDoesNotReadSource() {
        var anonymous=new SessionContext("anonymous","zh-CN",Map.of());
        var result=policy.prepare(new BusinessDomainPolicy.Input(anonymous,"去现在营业的咖啡厅",Map.of(),null),
            (c,t)->{throw new AssertionError("No anonymous fallback execution");}).join().orElseThrow();
        notExecutable(result);assertEquals(0,prepares);assertEquals(0,reads);
    }
    @Test void changedQueryCannotAuthorizeOriginalConditions() {
        var offered=offer();var other=new Query("咖啡厅","上海","","咖啡厅","","",true);
        refreshed=CompletableFuture.completedFuture(new Snapshot(other,"v2",initial.allowedSources(),initial.places()));
        notExecutable(choose(offered,0).join().orElseThrow());
    }
    @Test void cancellationPropagatesToPendingSourceRead() {
        var offered=offer();refreshed=new CompletableFuture<>();var result=choose(offered,0);
        assertTrue(result.cancel(true));assertTrue(refreshed.isCancelled());assertTrue(result.isCancelled());
    }
    @Test void sourceCompletionAtExpiryCannotExecute() {
        var offered=offer();refreshed=new CompletableFuture<>();var result=choose(offered,0);
        now.set(offered.validUntilMs());refreshed.complete(initial);notExecutable(result.join().orElseThrow());
    }
    @Test void preparationUnavailableReturnsNonExecutableError() {initial=null;notExecutable(offer());}
}
