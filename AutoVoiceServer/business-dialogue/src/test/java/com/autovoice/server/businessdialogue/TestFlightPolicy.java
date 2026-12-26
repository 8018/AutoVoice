package com.autovoice.server.businessdialogue;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.DialogueProposal;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Test fixture only. No inventory, payment or ticket issuance integration exists. */
final class TestFlightPolicy implements BusinessDomainPolicy {
    public String domain(){return "test_flight";}
    public boolean accepts(String transcript){return transcript.startsWith("测试机票");}
    public CompletableFuture<Optional<Decision>> prepare(Input input,BiFunction<SessionContext,String,CompletableFuture<Reply>> unused) {
        var slots=new HashMap<>(input.slots());String text=input.transcript();
        if(text.startsWith("清除日期")){slots.remove("date");slots.remove("selectedFlight");}
        else if(text.startsWith("改成")){slots.put("date",text.substring(2));slots.remove("selectedFlight");}
        else if(input.expectation() instanceof DialogueProposal.AskInfo ask)slots.put(ask.slot(),text);
        if(!slots.containsKey("departure"))return result(slots,new DialogueProposal.AskInfo("测试行程从哪个城市出发？","departure",DialogueProposal.AnswerType.CITY,DialogueProposal.Completion.RETURN_TO_CLOUD));
        if(!slots.containsKey("date"))return result(slots,new DialogueProposal.AskInfo("测试行程哪天出发？","date",DialogueProposal.AnswerType.DATE,DialogueProposal.Completion.RETURN_TO_CLOUD));
        return result(slots,new DialogueProposal.Select("请选择测试航班，未出票","flights",List.of(new DialogueProposal.Candidate("flight1","测试航班一",null),new DialogueProposal.Candidate("flight2","测试航班二",null)),DialogueProposal.Completion.RETURN_TO_CLOUD));
    }
    public CompletableFuture<Optional<Decision>> event(Input input,DialogueEvent event) {
        var slots=new HashMap<>(input.slots());
        if(event.event()==DialogueEvent.Type.SELECT){slots.put("selectedFlight",event.candidateId());return result(slots,new DialogueProposal.Confirm("确认测试行程？不会出票","test-itinerary",null,DialogueProposal.Completion.RETURN_TO_CLOUD));}
        if(event.event()==DialogueEvent.Type.CONFIRM)return result(slots,new DialogueProposal.Result("测试行程已确认，未出票",DialogueProposal.Completion.NONE));
        return CompletableFuture.completedFuture(Optional.empty());
    }
    private static CompletableFuture<Optional<Decision>> result(Map<String,String> slots,DialogueProposal.Directive directive){return CompletableFuture.completedFuture(Optional.of(new Decision(slots,directive)));}
}
