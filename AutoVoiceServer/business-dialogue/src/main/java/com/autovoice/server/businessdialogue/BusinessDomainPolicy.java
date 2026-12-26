package com.autovoice.server.businessdialogue;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.dialogue.DialogueProposal;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Pure domain preparation: domain policies cannot commit tasks or execute external writes. */
public interface BusinessDomainPolicy {
    record Input(SessionContext context,String transcript,Map<String,String> slots,DialogueProposal.Directive expectation) {
        public Input { slots=Map.copyOf(slots); }
    }
    record Decision(Map<String,String> slots,DialogueProposal.Directive directive,long validUntilMs) {
        public Decision(Map<String,String> slots,DialogueProposal.Directive directive) { this(slots,directive,Long.MAX_VALUE); }
        public Decision { slots=Map.copyOf(slots);java.util.Objects.requireNonNull(directive);if(validUntilMs<=0)throw new IllegalArgumentException("invalid evidence expiry"); }
    }
    String domain();
    boolean accepts(String transcript);
    CompletableFuture<Optional<Decision>> prepare(Input input,
            BiFunction<SessionContext,String,CompletableFuture<Reply>> fallback);
    default CompletableFuture<Optional<Decision>> event(Input input,DialogueEvent event) {
        return CompletableFuture.completedFuture(Optional.empty());
    }
}
