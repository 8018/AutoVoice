package com.autovoice.server.contracts.dialogue;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.SessionContext;

import com.fasterxml.jackson.annotation.JsonInclude;

import static com.autovoice.server.contracts.dialogue.DialogueWire.*;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Transport-independent business dialogue. Output permission must precede stage. */
public interface BusinessDialogue {
    static RequestMemory parseMemory(Object value, String conversation, String request) {
        return DialogueWire.parse(value, conversation, request);
    }

    String CAPABILITY="business_dialogue_v1";
    String ATTR_CONNECTION="businessDialogueConnection";
    String ATTR_CONTEXT="businessContext";
    String ATTR_READ_ONLY="businessDialogueReadOnly";
    enum InputStatus { ACCEPTED, ADOPTION_PENDING, CONTEXT_MISSING, STALE_REVISION, TASK_CLOSED, EXPIRED, UNSUPPORTED_CAPABILITY }
    record EventResponse(DialogueEventResult receipt, DialogueProposal proposal) {}
    boolean available();
    SessionContext connect(SessionContext context,String connectionId);
    void disconnect(SessionContext context);
    CompletableFuture<Reply> complete(SessionContext context,String transcript,
            BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback);
    boolean stage(SessionContext context,DialogueProposal proposal);
    InputStatus validateInput(SessionContext context,BusinessContext input);
    CompletableFuture<EventResponse> event(SessionContext context,DialogueEvent event);
    BusinessDialogue NONE=new BusinessDialogue() {
        public boolean available(){return false;}
        public SessionContext connect(SessionContext context,String connectionId){return context;}
        public void disconnect(SessionContext context){}
        public CompletableFuture<Reply> complete(SessionContext context,String transcript,BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback){return fallback.apply(context,transcript);}
        public boolean stage(SessionContext context,DialogueProposal proposal){return false;}
        public InputStatus validateInput(SessionContext context,BusinessContext input){return InputStatus.UNSUPPORTED_CAPABILITY;}
        public CompletableFuture<EventResponse> event(SessionContext context,DialogueEvent event){return CompletableFuture.completedFuture(new EventResponse(new DialogueEventResult(event.eventId(),event.businessTaskId(),DialogueEventResult.Status.UNSUPPORTED_CAPABILITY,null,null),null));}
    };

    /** Immutable input-start snapshot; never substitute a later session revision. */
    public record BusinessContext(String businessTaskId,long businessRevision,String expectationId) implements SessionContext.Attribute {
        public BusinessContext { id(businessTaskId);integer(businessRevision);id(expectationId); }
        public static BusinessContext parse(Object value) {
            var n=node(value);fields(n,"businessTaskId","businessRevision","expectationId");
            return new BusinessContext(id(n,"businessTaskId"),integer(n,"businessRevision"),id(n,"expectationId"));
        }
    }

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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DialogueEventResult(String inReplyToEventId,String businessTaskId,Status status,String proposalId,Long committedRevision) {
        public enum Status { ACCEPTED,DUPLICATE,STALE_REVISION,EVENT_CONFLICT,CONTEXT_MISSING,TASK_CLOSED,EXPIRED,BUSY,INVALID_REQUEST,UNSUPPORTED_CAPABILITY }
        public DialogueEventResult { id(inReplyToEventId);id(businessTaskId);if(status==null)throw bad("status required");if(proposalId!=null)id(proposalId);if(committedRevision!=null)integer(committedRevision); }
        public static DialogueEventResult parse(Object value) {
            var n=node(value);fields(n,"inReplyToEventId","businessTaskId","status","proposalId","committedRevision");
            return new DialogueEventResult(id(n,"inReplyToEventId"),id(n,"businessTaskId"),enumeration(n,"status",Status.class),optionalId(n,"proposalId"),n.has("committedRevision")?integer(n,"committedRevision"):null);
        }
    }
}
