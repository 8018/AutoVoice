package com.autovoice.server.contracts;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Transport-independent business dialogue. Output permission must precede stage. */
public interface BusinessDialogue {
    String CAPABILITY="business_dialogue_v1";
    String ORDERED_TRIP_CAPABILITY="navigation_ordered_trip_v1";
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
}
