package com.autovoice.server.contracts;

import com.fasterxml.jackson.annotation.JsonInclude;
import static com.autovoice.server.contracts.DialogueJson.*;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record DialogueEvent(String sessionId,String eventId,Type event,String businessTaskId,long baseRevision,
        String proposalId,String expectationId,String candidateSetId,String candidateId,String objectId,
        String reason,String commandId,ExecutionResult result) {
    public enum Type { ADOPT_PROPOSAL, SELECT, CONFIRM, REJECT, CLOSE, EXECUTION_RESULT }
    public enum ExecutionResult { HANDOFF_ACCEPTED, STARTED, FAILED, UNKNOWN }
    public DialogueEvent {
        id(sessionId);id(eventId);id(businessTaskId);integer(baseRevision);
        if(event==null)throw bad("event required");
        switch(event) {
            case ADOPT_PROPOSAL -> id(proposalId);
            case SELECT -> {id(expectationId);id(candidateSetId);id(candidateId);}
            case CONFIRM,REJECT -> {id(expectationId);id(objectId);}
            case CLOSE -> id(reason);
            case EXECUTION_RESULT -> {id(proposalId);id(commandId);if(result==null)throw bad("result required");}
        }
        if(event!=Type.ADOPT_PROPOSAL&&event!=Type.EXECUTION_RESULT&&proposalId!=null
                ||event!=Type.SELECT&&(candidateSetId!=null||candidateId!=null)
                ||event!=Type.SELECT&&event!=Type.CONFIRM&&event!=Type.REJECT&&expectationId!=null
                ||event!=Type.CONFIRM&&event!=Type.REJECT&&objectId!=null
                ||event!=Type.CLOSE&&reason!=null
                ||event!=Type.EXECUTION_RESULT&&(commandId!=null||result!=null))throw bad("event branch fields");
    }
    public static DialogueEvent parse(Object value) {
        var n=node(value);var type=enumeration(n,"event",Type.class);
        String[] extra=switch(type){
            case ADOPT_PROPOSAL -> new String[]{"proposalId"};
            case SELECT -> new String[]{"expectationId","candidateSetId","candidateId"};
            case CONFIRM,REJECT -> new String[]{"expectationId","objectId"};
            case CLOSE -> new String[]{"reason"};
            case EXECUTION_RESULT -> new String[]{"proposalId","commandId","result"};
        };
        var allowed=new java.util.ArrayList<>(java.util.List.of("sessionId","eventId","event","businessTaskId","baseRevision"));allowed.addAll(java.util.List.of(extra));fields(n,allowed.toArray(String[]::new));
        return new DialogueEvent(id(n,"sessionId"),id(n,"eventId"),type,id(n,"businessTaskId"),integer(n,"baseRevision"),
                optionalId(n,"proposalId"),optionalId(n,"expectationId"),optionalId(n,"candidateSetId"),optionalId(n,"candidateId"),optionalId(n,"objectId"),
                optionalId(n,"reason"),optionalId(n,"commandId"),n.has("result")?enumeration(n,"result",ExecutionResult.class):null);
    }
}
