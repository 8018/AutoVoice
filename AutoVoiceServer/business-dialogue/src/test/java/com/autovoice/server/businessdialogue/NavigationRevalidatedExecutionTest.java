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

/** Actual business runtime; only the external evidence read is controlled. No real attribute/vehicle source. */
class NavigationRevalidatedExecutionTest {
    final java.util.concurrent.atomic.AtomicLong now=new java.util.concurrent.atomic.AtomicLong(1_790_000_000_000L);
    final Clock clock=new Clock(){public java.time.ZoneId getZone(){return java.time.ZoneOffset.UTC;}public Clock withZone(java.time.ZoneId zone){return this;}public Instant instant(){return Instant.ofEpochMilli(now.get());}};
    final long evidenceDeadline=now.get()+5_000;
    boolean selection;
    boolean localConfirmation;
    final java.util.concurrent.atomic.AtomicInteger evidenceReads=new java.util.concurrent.atomic.AtomicInteger();
    final DialogueProposal.Command command=new DialogueProposal.Command("verified-command","NAVIGATE",
        new DialogueProposal.Destination("北京南站",39.865246,116.378517,DialogueProposal.CoordinateSystem.GCJ02));
    final CompletableFuture<Optional<BusinessDomainPolicy.Decision>> evidence=new CompletableFuture<>();
    final BusinessDomainPolicy policy=new BusinessDomainPolicy() {
        public String domain(){return "navigation";} public boolean accepts(String text){return true;}
        public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){
            if(selection)return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(),new DialogueProposal.Select("请选择核验后的地点","verified-list",
                List.of(new DialogueProposal.Candidate("first-candidate","北京南站",new DialogueProposal.Command("first-command","NAVIGATE",command.destination())),
                    new DialogueProposal.Candidate("verified-candidate","北京南站",command)),DialogueProposal.Completion.RETURN_TO_CLOUD),evidenceDeadline)));
            return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(),
                new DialogueProposal.Confirm("确认前往北京南站，确认后重新核验条件","verified-place",command,localConfirmation?DialogueProposal.Completion.LOCAL_EXECUTE:DialogueProposal.Completion.RETURN_TO_CLOUD),evidenceDeadline)));
        }
        public CompletableFuture<Optional<Decision>> event(Input input,DialogueEvent event){evidenceReads.incrementAndGet();return evidence;}
    };
    final BusinessDialogueService service=new BusinessDialogueService(new BusinessTaskStore(clock,Duration.ofMinutes(5),Duration.ofMinutes(2),16,16,32,64),List.of(policy),clock,Duration.ofMinutes(2),32,64);
    final SessionContext context=service.connect(new SessionContext("verification-session","zh-CN",Map.of()),"verification-connection");
    final BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback=(c,t)->CompletableFuture.completedFuture(Reply.ofText("不可执行"));
    DialogueProposal offered(){
        var p=service.complete(context,"去北京南站",fallback).join().dialogue();
        assertTrue(service.stage(context,p));
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,new DialogueEvent(context.sessionId(),"adopt",DialogueEvent.Type.ADOPT_PROPOSAL,
            p.businessTaskId(),p.baseRevision(),p.proposalId(),null,null,null,null,null,null,null)).join().receipt().status());return p;
    }
    DialogueEvent confirm(DialogueProposal p){return new DialogueEvent(context.sessionId(),"confirm",DialogueEvent.Type.CONFIRM,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),null,null,"verified-place",null,null,null);}
    void verified(DialogueProposal.Command chosen){evidence.complete(Optional.of(new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Execute("条件已核验，提交所选行程",chosen,DialogueProposal.Completion.LOCAL_EXECUTE),evidenceDeadline)));}

    @Test void explicitCloudConfirmationWaitsForEvidenceThenAuthorizesOnlyThatCommand() {
        var p=offered();var event=confirm(p);var pending=service.event(context,event);assertFalse(pending.isDone());
        verified(command);var result=pending.join();assertEquals(DialogueEventResult.Status.ACCEPTED,result.receipt().status());
        assertNotNull(result.proposal());assertEquals(command,((DialogueProposal.Execute)result.proposal().directive()).command());
        assertTrue(service.stage(context,result.proposal()));assertEquals(result,service.event(context,event).join());
    }
    @Test void spokenCloudConfirmationUsesSameExplicitAuthority() {
        var p=offered();var input=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var pending=service.complete(input,"确认",fallback);assertFalse(pending.isDone());verified(command);
        var reply=pending.join();assertEquals("dialogue",reply.kind());assertInstanceOf(DialogueProposal.Execute.class,reply.dialogue().directive());
    }
    @Test void sourceCannotSwapTheConfirmedCommandEvenWithSameLabel() {
        var pending=service.event(context,confirm(offered()));
        verified(new DialogueProposal.Command("other-command","NAVIGATE",command.destination()));
        assertNull(pending.join().proposal());
    }
    @Test void cancelledTaskRejectsLateSuccessfulRevalidation() {
        var p=offered();var pending=service.event(context,confirm(p));
        service.event(context,new DialogueEvent(context.sessionId(),"close",DialogueEvent.Type.CLOSE,p.businessTaskId(),p.nextRevision(),null,null,null,null,null,"cancelled",null,null)).join();
        verified(command);assertNull(pending.join().proposal());
    }
    @Test void failedRevalidationReturnsExplanationWithoutExecutableCommand() {
        var pending=service.event(context,confirm(offered()));
        evidence.complete(Optional.of(new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Error("证据已经过期，请重新选择","EVIDENCE_EXPIRED",DialogueProposal.Completion.NONE))));
        assertInstanceOf(DialogueProposal.Error.class,pending.join().proposal().directive());
    }
    @Test void sourceDeadlineBoundsBothConfirmationAndExecutionProposal() {
        var p=offered();assertEquals(evidenceDeadline,p.expiresAtMs());
        var pending=service.event(context,confirm(p));verified(command);
        assertEquals(evidenceDeadline,pending.join().proposal().expiresAtMs());
    }
    @Test void exactExpiryCannotAuthorizeLateRevalidation() {
        var p=offered();var pending=service.event(context,confirm(p));now.set(evidenceDeadline);verified(command);
        assertNull(pending.join().proposal());
    }
    @Test void explicitCloudSelectionAlsoWaitsAndBindsTheExactCandidate() {
        selection=true;var p=offered();
        var event=new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),"verified-list","verified-candidate",null,null,null,null);
        var pending=service.event(context,event);assertFalse(pending.isDone());verified(command);
        assertInstanceOf(DialogueProposal.Execute.class,pending.join().proposal().directive());
    }
    @Test void wrongObjectOrCandidateDoesNotStartAnEvidenceRead() {
        var p=offered();var event=new DialogueEvent(context.sessionId(),"wrong",DialogueEvent.Type.CONFIRM,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),null,null,"another-place",null,null,null);
        assertEquals(DialogueEventResult.Status.INVALID_REQUEST,service.event(context,event).join().receipt().status());
        assertEquals(0,evidenceReads.get());
    }
    @Test void localSpokenConfirmationCannotExtendTheOriginalEvidenceDeadline() {
        localConfirmation=true;var p=offered();now.addAndGet(1_000);
        var input=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(p.businessTaskId(),p.nextRevision(),p.expectationId()));
        var execute=service.complete(input,"确认",fallback).join().dialogue();assertNotNull(execute);
        assertEquals(evidenceDeadline,execute.expiresAtMs());
        now.set(evidenceDeadline);assertFalse(service.stage(context,execute));
    }
    @Test void reconnectRejectsLateEvidenceWithoutChangingTheNewConnection() {
        var p=offered();var pending=service.event(context,confirm(p));
        var replacement=service.connect(new SessionContext(context.sessionId(),"zh-CN",Map.of()),"replacement");
        verified(command);assertNull(pending.join().proposal());assertFalse(service.stage(replacement,p));
    }
    @Test void refreshedEvidenceCanExpireWhileOriginalConfirmationRemainsValid() {
        var p=offered();var pending=service.event(context,confirm(p));now.addAndGet(1000);
        evidence.complete(Optional.of(new BusinessDomainPolicy.Decision(Map.of(),new DialogueProposal.Execute("核验结果",command,DialogueProposal.Completion.LOCAL_EXECUTE),now.get())));
        assertNull(pending.join().proposal());assertTrue(now.get()<p.expiresAtMs());
    }
    @Test void invalidCandidateAndCandidateSetDoNotReadEvidence() {
        selection=true;var p=offered();
        for(var pair:List.of(List.of("wrong-set","verified-candidate"),List.of("verified-list","wrong-candidate"))) {
            var event=new DialogueEvent(context.sessionId(),UUID.randomUUID().toString(),DialogueEvent.Type.SELECT,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),pair.get(0),pair.get(1),null,null,null,null);
            assertEquals(DialogueEventResult.Status.INVALID_REQUEST,service.event(context,event).join().receipt().status());
        }
        assertEquals(0,evidenceReads.get());
    }
    @Test void evidenceCannotReplaceSecondSelectionWithFirstOfferedCandidate() {
        selection=true;var p=offered();
        var event=new DialogueEvent(context.sessionId(),"second",DialogueEvent.Type.SELECT,p.businessTaskId(),p.nextRevision(),null,p.expectationId(),"verified-list","verified-candidate",null,null,null,null);
        var pending=service.event(context,event);
        verified(new DialogueProposal.Command("first-command","NAVIGATE",command.destination()));assertNull(pending.join().proposal());
    }
}
