package com.autovoice.server.contracts.dialogue;

import com.autovoice.server.contracts.*;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEventResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.StreamSupport;
import static org.junit.jupiter.api.Assertions.*;

class DialogueWireContractsTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    @TestFactory Iterable<DynamicTest> sharedWireFixturesBindActualJavaParsers() throws Exception {
        var input=getClass().getResourceAsStream("/business-dialogue-wire-v1.json");
        assertNotNull(input,"shared wire fixtures must be present");
        JsonNode cases;try(input){cases=JSON.readTree(input);}
        return StreamSupport.stream(cases.spliterator(),false).map(c->DynamicTest.dynamicTest(c.path("id").asText(),()->{
            org.junit.jupiter.api.function.Executable parse=()->parse(c.path("kind").asText(),c.get("value"));
            if(c.path("valid").booleanValue()) {
                assertDoesNotThrow(parse);
                Object parsed=parse(c.path("kind").asText(),c.get("value"));
                assertEquals(c.get("value"),JSON.readTree(JSON.writeValueAsString(parsed)),"typed serialization must preserve the complete wire value");
            } else assertThrows(IllegalArgumentException.class,parse);
        })).toList();
    }
    private static Object parse(String kind,JsonNode n) {
        return switch(kind){case "proposal"->DialogueProposal.parse(n);case "event"->DialogueEvent.parse(n);case "receipt"->DialogueEventResult.parse(n);case "context"->BusinessContext.parse(n);default->throw new AssertionError(kind);};
    }
    @Test void candidateListsAreDefensivelyCopiedAndCannotBeMutated() {
        var candidates=new java.util.ArrayList<DialogueProposal.Candidate>();
        candidates.add(new DialogueProposal.Candidate("c1","北京南站",null));
        var select=new DialogueProposal.Select("请选择","set1",candidates,DialogueProposal.Completion.RETURN_TO_CLOUD);
        candidates.clear();assertEquals(1,select.candidates().size());
        assertThrows(UnsupportedOperationException.class,()->select.candidates().clear());
    }
    @Test void remoteSelectionMayReferenceSameCommandWhileLocalSelectionRequiresUniqueCommands() {
        var command=new DialogueProposal.Command("cmd","NAVIGATE",new DialogueProposal.Destination("北京南站",39.86,116.37,DialogueProposal.CoordinateSystem.WGS84));
        var candidates=List.of(new DialogueProposal.Candidate("c1","南站",command),new DialogueProposal.Candidate("c2","南站东门",command));
        assertDoesNotThrow(()->new DialogueProposal.Select("请选择","set",candidates,DialogueProposal.Completion.RETURN_TO_CLOUD));
        assertThrows(IllegalArgumentException.class,()->new DialogueProposal.Select("请选择","set",candidates,DialogueProposal.Completion.LOCAL_EXECUTE));
    }
    @Test void safeIntegerUpperBoundaryAndExplicitNullAreStrict() {
        assertDoesNotThrow(()->BusinessContext.parse(java.util.Map.of("businessTaskId","t","businessRevision",9_007_199_254_740_991L,"expectationId","e")));
        assertThrows(IllegalArgumentException.class,()->BusinessContext.parse(java.util.Map.of("businessTaskId","t","businessRevision",9_007_199_254_740_992L,"expectationId","e")));
        assertThrows(IllegalArgumentException.class,()->BusinessContext.parse(java.util.Map.of("businessTaskId","t","businessRevision",1.0,"expectationId","e")));
        assertThrows(IllegalArgumentException.class,()->DialogueEventResult.parse(JSON.readTree("{\"inReplyToEventId\":\"e\",\"businessTaskId\":\"t\",\"status\":\"ACCEPTED\",\"proposalId\":null}")));
    }
    @Test void fullPayloadUtf8BudgetIsSeparateFromIndividualFieldLengths() {
        var command=new DialogueProposal.Command("cmd","NAVIGATE",new DialogueProposal.Destination("京".repeat(512),90,180,DialogueProposal.CoordinateSystem.WGS84));
        var candidates=new java.util.ArrayList<DialogueProposal.Candidate>();
        for(int i=0;i<20;i++)candidates.add(new DialogueProposal.Candidate("c"+i,"京".repeat(512),new DialogueProposal.Command("cmd"+i,"NAVIGATE",command.destination())));
        var select=new DialogueProposal.Select("京".repeat(2048),"set",candidates,DialogueProposal.Completion.LOCAL_EXECUTE);
        assertThrows(IllegalArgumentException.class,()->new DialogueProposal("t",0,1,"p","e","navigation",1,select));
    }
}
