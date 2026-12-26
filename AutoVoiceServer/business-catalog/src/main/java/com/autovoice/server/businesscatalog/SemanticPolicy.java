package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SemanticCandidate.Origin;

/** Apply business restrictions before selecting a wire candidate for the legacy reply channel. */
public final class SemanticPolicy {
    private SemanticPolicy() {}

    public static SemanticCandidate.Action action(Intent intent) {
        var action = new SemanticCandidate.Action("action", intent);
        if (!validSlots(action.intent())) throw new IllegalArgumentException("unexpected slots");
        return action;
    }

    private static boolean validSlots(Intent intent) {
        return intent.slots().isEmpty() || !("window".equals(intent.domain())
                || "conversation".equals(intent.domain()) || stop(intent));
    }

    private static boolean stop(Intent intent) {
        return "navigation".equals(intent.domain()) && "stop_navigation".equals(intent.intent());
    }

    /** Recheck even pre-bound candidates supplied by an alternate provider. */
    public static boolean accepts(SemanticCandidate candidate) {
        if (candidate == null || !(candidate.result() instanceof SemanticCandidate.Action a)) return true;
        Intent intent = a.intent();
        return validSlots(intent)
                && !(stop(intent) && candidate.origin() == Origin.cloud_llm)
                && !("climate".equals(intent.domain()) && candidate.origin() != Origin.cloud_nlu);
    }

    private static void validate(SemanticCandidate candidate) {
        if (!accepts(candidate)) throw new IllegalArgumentException("unsupported semantic action");
    }

    /** Preserve transport-only audio/ASR metadata while binding the final semantics. */
    public static Reply bindLlm(Reply reply, String turnId) {
        if (reply.candidate() != null) validate(reply.candidate());
        if (turnId == null || turnId.isBlank() || reply.dialogue() != null) return reply;
        if (reply.candidate() != null) {
            if (!turnId.equals(reply.candidate().turnId())) throw new IllegalArgumentException("stale candidate");
            return reply;
        }
        String speech = reply.speakText();
        if (reply.intent() == null && (speech == null || speech.isBlank())) return reply;
        SemanticCandidate.Result result = reply.intent() == null
                ? new SemanticCandidate.Text("answer", speech)
                : action(reply.intent());
        var bound = SemanticCandidate.llm(turnId, result);
        validate(bound);
        if (!"audio".equals(reply.kind())) return Reply.fromCandidate(bound, turnId, speech);
        return new Reply(reply.kind(), reply.text(), speech, reply.mime(), reply.data(),
                result instanceof SemanticCandidate.Action a ? a.intent() : null, null, bound, null);
    }
}
