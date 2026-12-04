package com.autovoice.server.contracts;

import com.fasterxml.jackson.annotation.JsonInclude;
import static com.autovoice.server.contracts.DialogueJson.*;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record DialogueEventResult(String inReplyToEventId,String businessTaskId,Status status,String proposalId,Long committedRevision) {
    public enum Status { ACCEPTED,DUPLICATE,STALE_REVISION,EVENT_CONFLICT,CONTEXT_MISSING,TASK_CLOSED,EXPIRED,BUSY,INVALID_REQUEST,UNSUPPORTED_CAPABILITY }
    public DialogueEventResult { id(inReplyToEventId);id(businessTaskId);if(status==null)throw bad("status required");if(proposalId!=null)id(proposalId);if(committedRevision!=null)integer(committedRevision); }
    public static DialogueEventResult parse(Object value) {
        var n=node(value);fields(n,"inReplyToEventId","businessTaskId","status","proposalId","committedRevision");
        return new DialogueEventResult(id(n,"inReplyToEventId"),id(n,"businessTaskId"),enumeration(n,"status",Status.class),optionalId(n,"proposalId"),n.has("committedRevision")?integer(n,"committedRevision"):null);
    }
}
