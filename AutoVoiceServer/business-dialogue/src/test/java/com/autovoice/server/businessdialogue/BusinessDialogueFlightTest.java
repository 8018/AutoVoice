package com.autovoice.server.businessdialogue;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;
import com.autovoice.server.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BusinessDialogueFlightTest {
    final BusinessDialogueService service=new BusinessDialogueService(List.of(new TestFlightPolicy()));
    final SessionContext context=service.connect(new SessionContext("flight-session","zh-CN",Map.of()),"flight-connection");
    int sequence;
    DialogueProposal reply(DialogueProposal previous,String text){
        SessionContext input=previous==null?context:context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(previous.businessTaskId(),previous.nextRevision(),previous.expectationId()));
        return service.complete(input,text,(c,t)->{throw new AssertionError("fixture must not call real inventory or model");}).join().dialogue();
    }
    void adopt(DialogueProposal proposal){
        assertTrue(service.stage(context,proposal));
        var event=new DialogueEvent(context.sessionId(),"e"+(++sequence),DialogueEvent.Type.ADOPT_PROPOSAL,proposal.businessTaskId(),proposal.baseRevision(),proposal.proposalId(),null,null,null,null,null,null,null);
        assertEquals(DialogueEventResult.Status.ACCEPTED,service.event(context,event).join().receipt().status());
    }
    @Test void multiSlotSelectionCorrectionAndConfirmationUseSameRealTaskWithoutTicket() {
        var departure=reply(null,"测试机票");adopt(departure);assertEquals("departure",((DialogueProposal.AskInfo)departure.directive()).slot());
        var date=reply(departure,"上海");adopt(date);assertEquals("date",((DialogueProposal.AskInfo)date.directive()).slot());
        var options=reply(date,"2026-12-01");adopt(options);assertEquals(departure.businessTaskId(),options.businessTaskId());
        var select=new DialogueEvent(context.sessionId(),"select",DialogueEvent.Type.SELECT,options.businessTaskId(),options.nextRevision(),null,options.expectationId(),"flights","flight2",null,null,null,null);
        var confirm=service.event(context,select).join().proposal();adopt(confirm);assertInstanceOf(DialogueProposal.Confirm.class,confirm.directive());
        var corrected=reply(confirm,"改成2026-12-02");adopt(corrected);assertInstanceOf(DialogueProposal.Select.class,corrected.directive());
        var oldConfirm=new DialogueEvent(context.sessionId(),"old-confirm",DialogueEvent.Type.CONFIRM,confirm.businessTaskId(),confirm.nextRevision(),null,confirm.expectationId(),null,null,"test-itinerary",null,null,null);
        assertEquals(DialogueEventResult.Status.STALE_REVISION,service.event(context,oldConfirm).join().receipt().status());
        var selectAgain=new DialogueEvent(context.sessionId(),"select-again",DialogueEvent.Type.SELECT,corrected.businessTaskId(),corrected.nextRevision(),null,corrected.expectationId(),"flights","flight1",null,null,null,null);
        var finalConfirm=service.event(context,selectAgain).join().proposal();adopt(finalConfirm);
        var accept=new DialogueEvent(context.sessionId(),"accept",DialogueEvent.Type.CONFIRM,finalConfirm.businessTaskId(),finalConfirm.nextRevision(),null,finalConfirm.expectationId(),null,null,"test-itinerary",null,null,null);
        var result=service.event(context,accept).join().proposal();assertInstanceOf(DialogueProposal.Result.class,result.directive());assertTrue(result.directive().prompt().contains("未出票"));adopt(result);
        assertEquals(BusinessDialogue.InputStatus.TASK_CLOSED,service.validateInput(context,new BusinessContext(finalConfirm.businessTaskId(),finalConfirm.nextRevision(),finalConfirm.expectationId())));
    }
    @Test void spokenCloudSelectionAndConfirmationUseTheSameDomainEventPolicy() {
        var departure=reply(null,"测试机票");adopt(departure);
        var date=reply(departure,"上海");adopt(date);
        var options=reply(date,"2026-12-01");adopt(options);
        var confirm=reply(options,"第二个");assertInstanceOf(DialogueProposal.Confirm.class,confirm.directive());adopt(confirm);
        var result=reply(confirm,"确认");assertInstanceOf(DialogueProposal.Result.class,result.directive());assertTrue(result.directive().prompt().contains("未出票"));
    }
}
