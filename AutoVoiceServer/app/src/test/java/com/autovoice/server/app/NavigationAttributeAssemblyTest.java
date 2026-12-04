package com.autovoice.server.app;

import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.contracts.*;
import com.autovoice.server.navigation.*;
import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual app assembly, navigation policy, verifier, task service; controlled external authority. */
class NavigationAttributeAssemblyTest {
    final AgentExecutionRuntime runtime=new AgentExecutionRuntime();
    final McpSkillRegistry registry=mock(McpSkillRegistry.class);
    final Query query=new Query("咖啡厅","北京","","咖啡厅","","",true);
    final Snapshot snapshot=snapshot();
    Snapshot prepared=snapshot;
    boolean supportsFailure;
    final CompletableFuture<Snapshot> current=new CompletableFuture<>();
    int reads;
    int revisions;
    final NavigationAttributeSource source=new NavigationAttributeSource() {
        public boolean supports(String text){if(supportsFailure)throw new IllegalStateException("controlled routing outage");return text!=null&&text.contains("营业");}
        public CompletableFuture<Snapshot> prepare(SessionContext c,String text){assertEquals("device",c.owner());return CompletableFuture.completedFuture(prepared);}
        public CompletableFuture<Snapshot> current(SessionContext c,Query q){assertEquals("device",c.owner());assertEquals(query,q);reads++;return current;}
        public CompletableFuture<Snapshot> revise(SessionContext c,Query original,String text){assertEquals(query,original);revisions++;return CompletableFuture.completedFuture(prepared);}
    };
    final BusinessDialogue service=new BusinessBackendConfig().businessDialogue(true,registry,runtime,source);
    final SessionContext context=service.connect(new SessionContext("public-attribute","zh-CN",Map.of(),"device","",1,1,Long.MAX_VALUE),"connection");
    @AfterEach void close(){runtime.close();}
    Snapshot snapshot() {
        var now=Instant.now();var places=new ArrayList<Place>();
        for(int n=1;n<=2;n++) {
            String id="public-"+n;
            var identity=new Evidence(id,"identity","",Truth.TRUE,Kind.OBSERVATION,"test-provider",now,now.plusSeconds(30),"v1","Asia/Shanghai",false);
            var open=new Evidence(id,"openNow","",Truth.TRUE,Kind.OBSERVATION,"test-provider",now,now.plusSeconds(30),"v1","Asia/Shanghai",false);
            places.add(new Place(id,"公开测试咖啡厅"+n,39.9087,116.3975+n*0.001,"GCJ02","咖啡厅","",identity,List.of(open)));
        }return new Snapshot(query,"v1",Set.of("test-provider"),places);
    }
    DialogueProposal offer() {
        var p=service.complete(context,"去现在营业的咖啡厅",(c,t)->CompletableFuture.completedFuture(Reply.ofText("legacy"))).join().dialogue();
        assertNotNull(p,"App assembly must route trusted attribute preparation into the real business service");
        assertInstanceOf(DialogueProposal.Select.class,p.directive());assertTrue(service.stage(context,p));
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,new DialogueEvent(context.sessionId(),"adopt",DialogueEvent.Type.ADOPT_PROPOSAL,
            p.businessTaskId(),p.baseRevision(),p.proposalId(),null,null,null,null,null,null,null)).join().receipt().status());return p;
    }
    DialogueEvent choose(DialogueProposal p) {var s=(DialogueProposal.Select)p.directive();return new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,
        p.businessTaskId(),p.nextRevision(),null,p.expectationId(),s.candidateSetId(),s.candidates().get(1).candidateId(),null,null,null,null);}
    @Test void actualAssemblyRevalidatesExactSecondChoiceBeforeExecution() {
        var p=offer();var pending=service.event(context,choose(p));assertFalse(pending.isDone());assertEquals(1,reads);current.complete(snapshot);
        var result=pending.join();var execute=assertInstanceOf(DialogueProposal.Execute.class,result.proposal().directive());
        assertEquals(((DialogueProposal.Select)p.directive()).candidates().get(1).command(),execute.command());assertTrue(service.stage(context,result.proposal()));
        assertEquals(result,service.event(context,choose(p)).join());assertEquals(1,reads);verifyNoInteractions(registry);
    }
    @Test void spokenSecondChoiceRunsSameSourceRevalidation() {
        var p=offer();var next=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var pending=service.complete(next,"第二个",(c,t)->{throw new AssertionError("Selection must not call model");});
        assertFalse(pending.isDone());current.complete(snapshot);
        assertEquals(((DialogueProposal.Select)p.directive()).candidates().get(1).command(),((DialogueProposal.Execute)pending.join().dialogue().directive()).command());assertEquals(1,reads);
    }
    @Test void cancellationWhileReadingCannotStartNavigation() {
        var p=offer();var pending=service.event(context,choose(p));
        service.event(context,new DialogueEvent(context.sessionId(),"close",DialogueEvent.Type.CLOSE,p.businessTaskId(),p.nextRevision(),null,null,null,null,null,"cancelled",null,null)).join();
        current.complete(snapshot);assertNull(pending.join().proposal());
    }
    @Test void reconnectRetiresLateAttributeRead() {
        var p=offer();var pending=service.event(context,choose(p));
        service.connect(new SessionContext(context.sessionId(),"zh-CN",Map.of(),"device","",1,1,Long.MAX_VALUE),"replacement");
        current.complete(snapshot);assertNull(pending.join().proposal());
    }
    @Test void failureProducesErrorAndNeverExecution() {
        var p=offer();var pending=service.event(context,choose(p));current.completeExceptionally(new IllegalStateException("test outage"));
        assertInstanceOf(DialogueProposal.Error.class,pending.join().proposal().directive());
    }
    @Test void providerIsAnInjectedDependencyOfActualBeanFactory() throws Exception {
        var method=BusinessBackendConfig.class.getMethod("businessDialogue",boolean.class,McpSkillRegistry.class,AgentExecutionRuntime.class,NavigationAttributeSource.class,NavigationChargingSource.class);
        assertTrue(method.isAnnotationPresent(org.springframework.context.annotation.Bean.class));
        assertSame(BusinessDialogue.NONE,new BusinessBackendConfig().businessDialogue(false,registry,runtime,source));assertEquals(0,reads);
    }
    @Test void sourceRoutingFailureClosesWithoutFallingThroughToOrdinarySearch() {
        supportsFailure=true;
        var result=service.complete(context,"去现在营业的咖啡厅",(c,t)->{throw new AssertionError("Cannot drop conditions on provider routing failure");}).join();
        assertInstanceOf(DialogueProposal.Error.class,result.dialogue().directive());assertEquals(0,reads);verifyNoInteractions(registry);
    }
    @Test void cancelWithoutSelectionDoesNotReadEvidence() {
        var p=offer();service.event(context,new DialogueEvent(context.sessionId(),"close",DialogueEvent.Type.CLOSE,p.businessTaskId(),p.nextRevision(),null,null,null,null,null,"cancelled",null,null)).join();
        assertEquals(0,reads);assertFalse(current.isDone());
    }
    @Test void revisedConditionsCreateNewCandidatesAndInvalidateOldChoice() {
        revisionInvalidatesOldChoice("换成有停车场且营业的咖啡厅");
    }
    @Test void ellipticalRevisionCreatesNewCandidatesAndInvalidatesOldChoice() {
        revisionInvalidatesOldChoice("还要有停车场");
    }
    private void revisionInvalidatesOldChoice(String revisionText) {
        var first=offer();var nextQuery=new Query("咖啡厅","北京","","咖啡厅","","停车场",true);
        var now=Instant.now();var places=snapshot.places().stream().map(p->{
            var facts=new ArrayList<>(p.attributes());facts.add(new Evidence(p.id(),"feature","停车场",Truth.TRUE,Kind.OBSERVATION,"test-provider",now,now.plusSeconds(30),"v2","Asia/Shanghai",false));
            return new Place(p.id(),p.name(),p.latitude(),p.longitude(),p.coordinateSystem(),p.category(),p.alias(),p.identity(),facts);
        }).toList();
        prepared=new Snapshot(nextQuery,"v2",snapshot.allowedSources(),places);
        var input=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(first.businessTaskId(),first.nextRevision(),first.expectationId()));
        var second=service.complete(input,revisionText,(c,t)->CompletableFuture.completedFuture(Reply.ofText("unexpected fallback"))).orTimeout(5,TimeUnit.SECONDS).join().dialogue();
        assertNotNull(second);assertEquals(first.businessTaskId(),second.businessTaskId());
        assertNotEquals(((DialogueProposal.Select)first.directive()).candidateSetId(),((DialogueProposal.Select)second.directive()).candidateSetId());
        assertTrue(service.stage(context,second));
        service.event(context,new DialogueEvent(context.sessionId(),"adopt-next",DialogueEvent.Type.ADOPT_PROPOSAL,second.businessTaskId(),second.baseRevision(),second.proposalId(),null,null,null,null,null,null,null)).join();
        assertNotEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,choose(first)).join().receipt().status());assertEquals(0,reads);
        assertEquals(1,revisions);
    }
    @Test void unavailableRevisionProducesNonExecutableQuestionAndRetiresOldSelection() {
        var first=offer();prepared=null;var input=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(first.businessTaskId(),first.nextRevision(),first.expectationId()));
        var second=service.complete(input,"换一个",(c,t)->CompletableFuture.completedFuture(Reply.ofText("unexpected fallback"))).orTimeout(5,TimeUnit.SECONDS).join().dialogue();
        assertNotNull(second);assertInstanceOf(DialogueProposal.AskInfo.class,second.directive());assertTrue(service.stage(context,second));
        service.event(context,new DialogueEvent(context.sessionId(),"adopt-next",DialogueEvent.Type.ADOPT_PROPOSAL,second.businessTaskId(),second.baseRevision(),second.proposalId(),null,null,null,null,null,null,null)).join();
        assertNotEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,choose(first)).join().receipt().status());assertEquals(0,reads);assertEquals(1,revisions);verifyNoInteractions(registry);
    }
}
