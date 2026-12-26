package com.autovoice.server.businessdialogue;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;

class BusinessDialogueSelectionFixtureTest {
    @TestFactory Iterable<DynamicTest> sharedSelectionPhrasesBindRealService() throws Exception {
        var input=getClass().getResourceAsStream("/business-dialogue-selection-v1.json");assertNotNull(input);
        var fixture=new ObjectMapper().readTree(input);input.close();var candidates=new ArrayList<DialogueProposal.Candidate>();
        for(var candidate:fixture.path("candidates")) {
            String id=candidate.path("candidateId").asText(),label=candidate.path("label").asText();
            candidates.add(new DialogueProposal.Candidate(id,label,new DialogueProposal.Command("cmd-"+id,"NAVIGATE",new DialogueProposal.Destination(label,39.9,116.4,DialogueProposal.CoordinateSystem.GCJ02))));
        }
        var tests=new ArrayList<DynamicTest>();
        for(var row:fixture.path("cases"))tests.add(DynamicTest.dynamicTest("choice: "+row.path("text").asText(),()->{
            BusinessDomainPolicy policy=new BusinessDomainPolicy(){
                public String domain(){return "navigation";}public boolean accepts(String text){return true;}
                public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){return CompletableFuture.completedFuture(Optional.of(new Decision(Map.of(),new DialogueProposal.Select("请选择","set",candidates,DialogueProposal.Completion.LOCAL_EXECUTE))));}
            };
            var service=new BusinessDialogueService(List.of(policy));var context=service.connect(new SessionContext("s","zh-CN",Map.of()),"connection");
            BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback=(c,t)->CompletableFuture.completedFuture(Reply.ofText("legacy"));
            var offered=service.complete(context,"导航",fallback).join().dialogue();assertTrue(service.stage(context,offered));
            service.event(context,new DialogueEvent("s","adopt",DialogueEvent.Type.ADOPT_PROPOSAL,offered.businessTaskId(),0,offered.proposalId(),null,null,null,null,null,null,null)).join();
            var fixed=context.withAttr(BusinessDialogue.ATTR_CONTEXT,new BusinessContext(offered.businessTaskId(),1,offered.expectationId()));
            var reply=service.complete(fixed,row.path("text").asText(),fallback).join();
            if(row.path("candidateId").isNull())assertFalse(reply.dialogue()!=null&&reply.dialogue().directive() instanceof DialogueProposal.Execute);
            else {var execute=assertInstanceOf(DialogueProposal.Execute.class,reply.dialogue().directive());assertEquals("cmd-"+row.path("candidateId").asText(),execute.command().commandId());}
        }));
        return tests;
    }
}
