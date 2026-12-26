package com.autovoice.server.businessdialogue;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;

class BusinessDialogueServiceTest {
    @Test void safetySelectionOnlyStagesFixedErrorWithoutReturningUnsafeDecision() {
        BusinessDomainPolicy policy = new BusinessDomainPolicy() {
            public String domain() { return "navigation"; }
            public boolean accepts(String text) { return true; }
            public CompletableFuture<Optional<Decision>> prepare(Input input,
                    BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback) {
                var select = new DialogueProposal.Select("请选择", "set1", List.of(
                        new DialogueProposal.Candidate("c1", "图书馆", null)), DialogueProposal.Completion.RETURN_TO_CLOUD);
                return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(), select)));
            }
            public CompletableFuture<Optional<Decision>> event(Input input, DialogueEvent event) {
                return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(),
                        new DialogueProposal.Result("政治话题", DialogueProposal.Completion.NONE))));
            }
        };
        var runtime = new BusinessDialogueService(List.of(policy));
        var connected = runtime.connect(new SessionContext("s1", "zh-CN", Map.of()), "conn");
        var first = runtime.complete(connected, "去图书馆", fallback).join().dialogue();
        assertTrue(runtime.stage(connected, first));
        runtime.event(connected, adopt(first, "adopt")).join();
        var choice = select(first, "click", "c1");
        var reply = runtime.event(connected, choice).join();
        var error = assertInstanceOf(DialogueProposal.Error.class, reply.proposal().directive());
        assertEquals("不支持这个问题，换个别的吧。", error.prompt());
        assertTrue(runtime.stage(connected, reply.proposal()));
        assertEquals(reply, runtime.event(connected, choice).join());
    }

    @Test void safetyRejectsBlockedBusinessPayloadBeforeCreatingProposal() {
        BusinessDomainPolicy policy = new BusinessDomainPolicy() {
            public String domain() { return "navigation"; }
            public boolean accepts(String text) { return true; }
            public CompletableFuture<Optional<Decision>> prepare(Input input,
                    BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback) {
                return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of("place","种族歧视"),
                        new DialogueProposal.Result("已找到", DialogueProposal.Completion.NONE))));
            }
        };
        var runtime = new BusinessDialogueService(List.of(policy));
        var connected = runtime.connect(new SessionContext("s1", "zh-CN", Map.of()), "conn");
        var result = runtime.complete(connected, "附近有哪些景点", fallback).join();
        assertNull(result.dialogue());
        assertEquals("不支持这个问题，换个别的吧。", result.text());
    }

    final Clock clock=Clock.systemUTC();
    final BusinessTaskStore store=new BusinessTaskStore(clock,Duration.ofMinutes(2),Duration.ofSeconds(30),4,8,16,32);
    final BusinessDialogueService service=new BusinessDialogueService(store,List.of(new TestPolicy()),clock,Duration.ofSeconds(30),16,16);
    final SessionContext ctx=service.connect(new SessionContext("s1","zh-CN",Map.of()),"conn1");
    final BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback=(c,t)->CompletableFuture.completedFuture(Reply.ofText("legacy:"+t));
    DialogueProposal prepare(){var reply=service.complete(ctx,"测试导航",fallback).join();assertEquals("dialogue",reply.kind());return reply.dialogue();}
    DialogueEvent adopt(DialogueProposal p,String id){return new DialogueEvent("s1",id,DialogueEvent.Type.ADOPT_PROPOSAL,p.businessTaskId(),p.baseRevision(),p.proposalId(),null,null,null,null,null,null,null);}
    DialogueEvent select(DialogueProposal p,String id,String candidate){return new DialogueEvent("s1",id,DialogueEvent.Type.SELECT,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),((DialogueProposal.Select)p.directive()).candidateSetId(),candidate,null,null,null,null);}
    @Test void pureDraftIsNotAdoptableAndFixedInputWaitsForAdoption() {
        var p=prepare();assertEquals(DialogueEventResult.Status.CONTEXT_MISSING,service.event(ctx,adopt(p,"early")).join().receipt().status());
        assertTrue(service.stage(ctx,p));
        var input=new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId());
        assertEquals(BusinessDialogue.InputStatus.ADOPTION_PENDING,service.validateInput(ctx,input));
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,adopt(p,"adopt")).join().receipt().status());
        assertEquals(BusinessDialogue.InputStatus.ACCEPTED,service.validateInput(ctx,input));
    }
    @Test void explicitSecondSelectionUsesExactCommandAndEventConflictCannotRebind() {
        var p=prepare();assertTrue(service.stage(ctx,p));service.event(ctx,adopt(p,"adopt")).join();
        var e=select(p,"select","c2");var response=service.event(ctx,e).join();assertEquals(DialogueEventResult.Status.ACCEPTED,response.receipt().status());
        assertNull(response.proposal(),"LOCAL_EXECUTE selection acknowledges the existing device command");
        assertEquals(response,service.event(ctx,e).join());
        assertEquals(DialogueEventResult.Status.EVENT_CONFLICT,service.event(ctx,select(p,"select","c1")).join().receipt().status());
        var competing=service.event(ctx,select(p,"other","c1")).join();assertNull(competing.proposal());
        assertEquals(DialogueEventResult.Status.EVENT_CONFLICT,service.event(ctx,execution(p,"wrong-command",p.nextRevision(),"cmd1",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,execution(p,"correct-command",p.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
    }
    @Test void closeAndReconnectVetoLateOutputWithoutReactivatingTask() {
        var p=prepare();assertTrue(service.stage(ctx,p));service.event(ctx,adopt(p,"adopt")).join();
        var fixed=ctx.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var execution=service.complete(fixed,"第一个",fallback).join().dialogue();
        var close=new DialogueEvent("s1","close",DialogueEvent.Type.CLOSE,p.businessTaskId(),p.nextRevision(),null,null,null,null,null,"USER_CANCELLED",null,null);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,close).join().receipt().status());
        assertFalse(service.stage(ctx,execution));assertEquals(service.event(ctx,close).join(),service.event(ctx,close).join());
        var replacement=service.connect(new SessionContext("s1","zh-CN",Map.of()),"conn2");
        assertFalse(service.stage(ctx,p));assertFalse(service.stage(replacement,p));
    }
    @Test void executionReceiptCanAdoptOnceAndHistoricalReceiptDoesNotRestoreExpectation() {
        var p=prepare();service.stage(ctx,p);service.event(ctx,adopt(p,"adopt")).join();
        var fixed=ctx.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var execute=service.complete(fixed,"第二个",fallback).join().dialogue();assertTrue(service.stage(ctx,execute));
        var receipt=new DialogueEvent("s1","done",DialogueEvent.Type.EXECUTION_RESULT,p.businessTaskId(),execute.baseRevision(),execute.proposalId(),null,null,null,null,null,"cmd2",DialogueEvent.ExecutionResult.HANDOFF_ACCEPTED);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,receipt).join().receipt().status());
        assertEquals(service.event(ctx,receipt).join(),service.event(ctx,receipt).join());
        assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED,service.validateInput(ctx,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId())));
    }
    @Test void providerAndCompletionListenersRunOutsideTransitionMonitor() {
        service.complete(new SessionContext("legacy","zh-CN",Map.of()),"hello",(c,t)->{
            assertFalse(Thread.holdsLock(service),"legacy provider must not run under service monitor");
            return CompletableFuture.completedFuture(Reply.ofText("ok"));
        }).join();
        var future=new CompletableFuture<Optional<BusinessDomainPolicy.Decision>>();
        BusinessDomainPolicy policy=new BusinessDomainPolicy(){
            public String domain(){return "test";}public boolean accepts(String text){return true;}
            public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){return future;}
        };
        var runtime=new BusinessDialogueService(store,List.of(policy),clock,Duration.ofSeconds(30),16,16);
        var connected=runtime.connect(new SessionContext("other","zh-CN",Map.of()),"other");
        var completed=runtime.complete(connected,"test",fallback).thenApply(reply->{assertFalse(Thread.holdsLock(runtime),"downstream callback must run outside transition monitor");return reply;});
        future.complete(Optional.of(new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Result("完成",DialogueProposal.Completion.NONE))));
        assertEquals("dialogue",completed.join().kind());
    }
    @Test void domainCannotInventExecutionWithoutAnExplicitChoice() {
        BusinessDomainPolicy policy=new BusinessDomainPolicy(){
            public String domain(){return "untrusted";}public boolean accepts(String text){return true;}
            public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){
                var command=new DialogueProposal.Command("cmd","NAVIGATE",new DialogueProposal.Destination("北京南站",39.8,116.4,DialogueProposal.CoordinateSystem.GCJ02));
                return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(),new DialogueProposal.Execute("自动执行",command,DialogueProposal.Completion.LOCAL_EXECUTE))));
            }
        };
        var runtime=new BusinessDialogueService(store,List.of(policy),clock,Duration.ofSeconds(30),16,16);
        var connected=runtime.connect(new SessionContext("other","zh-CN",Map.of()),"other");
        assertNotEquals("dialogue",runtime.complete(connected,"自动选最近的",fallback).join().kind());
    }
    @Test void stagedCorrectionBlocksOldSelectionUntilReplacementIsAdopted() {
        var first=prepare();service.stage(ctx,first);service.event(ctx,adopt(first,"adopt")).join();
        var fixed=ctx.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(first.businessTaskId(),first.nextRevision(),first.expectationId()));
        var replacement=service.complete(fixed,"改去天安门",fallback).join().dialogue();assertTrue(service.stage(ctx,replacement));
        assertNull(service.event(ctx,select(first,"old-choice","c1")).join().proposal());
        assertEquals(BusinessDialogue.InputStatus.ADOPTION_PENDING,service.validateInput(ctx,new BusinessContext(first.businessTaskId(),first.nextRevision(),first.expectationId())));
    }
    @Test void inFlightPreparationIsBoundedAndCancellationCannotPublishDraft() {
        var calls=new java.util.concurrent.atomic.AtomicInteger();var pending=new CompletableFuture<Optional<BusinessDomainPolicy.Decision>>();
        BusinessDomainPolicy policy=new BusinessDomainPolicy(){
            public String domain(){return "pending";}public boolean accepts(String text){return true;}
            public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){calls.incrementAndGet();return pending;}
        };
        var runtime=new BusinessDialogueService(store,List.of(policy),clock,Duration.ofSeconds(30),1,4);
        var connected=runtime.connect(new SessionContext("pending-session","zh-CN",Map.of()),"pending-connection");
        var first=runtime.complete(connected,"first",fallback);
        var second=runtime.complete(connected,"second",fallback);
        assertEquals(1,calls.get(),"capacity must be checked before launching a second remote read");assertTrue(second.isDone());
        first.cancel(true);assertTrue(pending.isCancelled());
    }
    @Test void exactCloseBypassesFullOrdinaryEventBudgetAndStillDeduplicates() {
        var runtime=new BusinessDialogueService(store,List.of(new TestPolicy()),clock,Duration.ofSeconds(30),8,1);
        var connected=runtime.connect(new SessionContext("close-session","zh-CN",Map.of()),"close-connection");
        var p=runtime.complete(connected,"测试导航",fallback).join().dialogue();runtime.stage(connected,p);
        var adoption=new DialogueEvent("close-session","adopt",DialogueEvent.Type.ADOPT_PROPOSAL,p.businessTaskId(),0,p.proposalId(),null,null,null,null,null,null,null);
        runtime.event(connected,adoption).join();
        var close=new DialogueEvent("close-session","close",DialogueEvent.Type.CLOSE,p.businessTaskId(),1,null,null,null,null,null,"USER_CANCELLED",null,null);
        var response=runtime.event(connected,close).join();assertEquals(DialogueEventResult.Status.ACCEPTED,response.receipt().status());assertEquals(response,runtime.event(connected,close).join());
        var conflict=new DialogueEvent("close-session","close",DialogueEvent.Type.CLOSE,p.businessTaskId(),1,null,null,null,null,null,"OTHER_REASON",null,null);
        assertEquals(DialogueEventResult.Status.EVENT_CONFLICT,runtime.event(connected,conflict).join().receipt().status());
    }
    @Test void androidLocalSelectionReturnsReceiptOnlyAndOriginalProposalExecutionReceiptUsesAdoptedRevision() {
        var proposal=prepare();service.stage(ctx,proposal);service.event(ctx,adopt(proposal,"adopt")).join();
        var selected=service.event(ctx,select(proposal,"local-select","c2")).join();
        assertEquals(DialogueEventResult.Status.ACCEPTED,selected.receipt().status());assertNull(selected.proposal(),"LOCAL_EXECUTE already executes on device; do not issue another command");
        var result=execution(proposal,"local-result",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.HANDOFF_ACCEPTED);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,result).join().receipt().status());
    }
    @Test void executionReceiptCanImplicitlyAdoptSelectAndUnknownConvergesWithoutChangingTerminalResult() {
        var proposal=prepare();service.stage(ctx,proposal);
        var unknown=execution(proposal,"unknown",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.UNKNOWN);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,unknown).join().receipt().status());
        var started=execution(proposal,"started",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.STARTED);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,started).join().receipt().status());
        assertEquals(DialogueEventResult.Status.DUPLICATE,service.event(ctx,execution(proposal,"again",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
        assertEquals(DialogueEventResult.Status.EVENT_CONFLICT,service.event(ctx,execution(proposal,"conflict",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.FAILED)).join().receipt().status());
    }
    @Test void lateExecutionReceiptCannotCloseAnAlreadyStagedReplacementExpectation() {
        var original=prepare();service.stage(ctx,original);service.event(ctx,adopt(original,"adopt")).join();
        var fixed=ctx.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(original.businessTaskId(),original.nextRevision(),original.expectationId()));
        var replacement=service.complete(fixed,"改去天安门",fallback).join().dialogue();assertTrue(service.stage(ctx,replacement));
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,execution(original,"late-original",original.nextRevision(),"cmd1",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,adopt(replacement,"adopt-replacement")).join().receipt().status());
        assertEquals(BusinessDialogue.InputStatus.ACCEPTED,service.validateInput(ctx,new BusinessContext(replacement.businessTaskId(),replacement.nextRevision(),replacement.expectationId())));
    }
    @Test void executionReceiptBeforeLocalSelectionAcknowledgesLateSameChoiceWithoutIssuingAnotherCommand() {
        var proposal=prepare();service.stage(ctx,proposal);service.event(ctx,adopt(proposal,"adopt")).join();
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,execution(proposal,"result-first",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
        var late=service.event(ctx,select(proposal,"late-selection","c2")).join();
        assertEquals(DialogueEventResult.Status.DUPLICATE,late.receipt().status());assertNull(late.proposal());
        assertEquals(DialogueEventResult.Status.EVENT_CONFLICT,service.event(ctx,select(proposal,"wrong-late-selection","c1")).join().receipt().status());
        assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED,service.validateInput(ctx,new BusinessContext(proposal.businessTaskId(),proposal.nextRevision(),proposal.expectationId())));
    }
    @Test void terminalExecutionCanOvertakeBothAdoptionAndSelectionWithoutReopeningTask() {
        var proposal=prepare();assertTrue(service.stage(ctx,proposal));
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(ctx,execution(proposal,"first-result",proposal.nextRevision(),"cmd2",DialogueEvent.ExecutionResult.STARTED)).join().receipt().status());
        assertEquals(DialogueEventResult.Status.DUPLICATE,service.event(ctx,adopt(proposal,"late-adoption")).join().receipt().status());
        assertEquals(DialogueEventResult.Status.DUPLICATE,service.event(ctx,select(proposal,"late-choice","c2")).join().receipt().status());
        assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED,service.validateInput(ctx,new BusinessContext(proposal.businessTaskId(),proposal.nextRevision(),proposal.expectationId())));
    }
    @Test void invalidDomainSnapshotSettlesInsteadOfLeavingOutputFuturePending() throws Exception {
        BusinessDomainPolicy policy=new BusinessDomainPolicy(){
            public String domain(){return "invalid";}public boolean accepts(String text){return true;}
            public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of("oversized","x".repeat(2049)),new DialogueProposal.Result("完成",DialogueProposal.Completion.NONE))));}
        };
        var runtime=new BusinessDialogueService(store,List.of(policy),clock,Duration.ofSeconds(30),16,16);
        var connected=runtime.connect(new SessionContext("invalid-session","zh-CN",Map.of()),"invalid-connection");
        assertEquals("text",runtime.complete(connected,"test",fallback).get(500,TimeUnit.MILLISECONDS).kind());
    }
    DialogueEvent execution(DialogueProposal proposal,String id,long revision,String command,DialogueEvent.ExecutionResult result){return new DialogueEvent("s1",id,DialogueEvent.Type.EXECUTION_RESULT,proposal.businessTaskId(),revision,proposal.proposalId(),null,null,null,null,null,command,result);}
    static final class TestPolicy implements BusinessDomainPolicy {
        public String domain(){return "navigation";}
        public boolean accepts(String text){return text.startsWith("测试");}
        public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){
            var candidates=new ArrayList<DialogueProposal.Candidate>();
            for(int i=1;i<=2;i++)candidates.add(new DialogueProposal.Candidate("c"+i,"北京南站"+i,new DialogueProposal.Command("cmd"+i,"NAVIGATE",new DialogueProposal.Destination("北京南站"+i,39.8+i/100.0,116.4,DialogueProposal.CoordinateSystem.GCJ02))));
            return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of("destination","北京南站"),new DialogueProposal.Select("请选择","set1",candidates,DialogueProposal.Completion.LOCAL_EXECUTE))));
        }
    }
}
