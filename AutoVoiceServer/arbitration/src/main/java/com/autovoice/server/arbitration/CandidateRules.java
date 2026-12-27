package com.autovoice.server.arbitration;

import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.dialogue.Reply;

/** Candidate acceptance and wording are independent of arrival order and deadlines. */
final class CandidateRules {
    private CandidateRules() {}

    static boolean priority(NluHit hit, String turnId) {
        return hit != null && SemanticPolicy.accepts(hit.candidate())
                && (hit.candidate() == null || hit.candidate().turnId().equals(turnId))
                && isPriorityNluCommand(hit.intent());
    }

    static boolean usable(Reply reply, String turnId) {
        return reply != null && SemanticPolicy.accepts(reply.candidate())
                && (reply.candidate() == null || reply.candidate().turnId().equals(turnId));
    }

    static Reply fallback() {
        return Reply.ofText("网络开小差了，请稍后再试");
    }

    static Reply reply(NluHit hit, String turnId) {
        String speech = "apply".equals(hit.intent().intent()) ? "收到空调指令" : SpeakTexts.speak(hit.intent());
        return hit.candidate() == null ? Reply.ofAction(hit.intent(), speech)
                : Reply.fromCandidate(hit.candidate(), turnId, speech);
    }

    private static boolean hasEmptySlots(Intent intent) {
        return intent.slots() != null && intent.slots().isEmpty();
    }

    private static boolean isPriorityNluCommand(Intent intent) {
        // BEGIN generated operations
        if ("conversation".equals(intent.domain()) && "exit_dialogue".equals(intent.intent())) return true;
        if ("navigation".equals(intent.domain()) && "stop_navigation".equals(intent.intent())) return hasEmptySlots(intent);
        if (!"climate".equals(intent.domain())) return false;
        return "apply".equals(intent.intent()) || "power_on".equals(intent.intent()) || "power_off".equals(intent.intent()) || "set_temperature".equals(intent.intent());
        // END generated operations
    }
}
