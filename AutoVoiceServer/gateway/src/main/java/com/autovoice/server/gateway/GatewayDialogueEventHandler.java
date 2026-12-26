package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.DialogueEvent;
import com.autovoice.server.contracts.SessionContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Handles business dialogue events and cancels targeted turns when a task closes. */
final class GatewayDialogueEventHandler {
    private GatewayDialogueEventHandler() {}

    static void handle(
            GatewayDownlink downlink,
            GatewayDialogueEndpoint dialogueEndpoint,
            Predicate<GatewayConnection> isCurrentConnection,
            BiConsumer<GatewayConnection, TurnRef> cancelTurn,
            GatewayConnection st,
            Map<String, Object> payload) {
        if (st.ctx == null || !st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session, st.ctx, "BAD_SESSION", "event session does not match connection", null);
            return;
        }
        if (!st.dialogueNegotiated) {
            downlink.sendError(st.session, st.ctx, "UNSUPPORTED_CAPABILITY", "business dialogue not negotiated", null);
            return;
        }
        SessionContext context = st.conversationScoped ? st.activeConversation : st.ctx;
        if (st.conversationScoped
                ? context == null || !context.attrs().get("conversationId").equals(payload.get("conversationId"))
                : payload.containsKey("conversationId")) {
            downlink.sendError(st.session, st.ctx, "CONTEXT_MISSING", "event conversation is not active", null);
            return;
        }
        var fields = new LinkedHashMap<>(payload);
        fields.remove("conversationId");
        fields.put("sessionId", context.sessionId());
        var event = DialogueEvent.parse(fields);
        // Freeze original operations before dispatch. A late decision must never target a replacement.
        var targets = new ArrayList<TurnRef>(3);
        long order;
        synchronized (st.turns) {
            var snapshot = st.turns.snapshot();
            order = snapshot.highWater();
            if (event.event() == DialogueEvent.Type.CLOSE) {
                for (var ref : new TurnRef[]{snapshot.queued(), snapshot.recording(), snapshot.processing()}) {
                    var owner = ref == null ? null : st.owners.get(ref);
                    if (owner != null && matchesBusinessTask(owner.context(), context, event)) targets.add(ref);
                }
            }
        }
        synchronized (st.dialogueGate) {
            if (st.closed) return;
            dialogueEndpoint.request(st.session, context, event, st.dialoguePending, st.dialogueGate,
                    () -> dialogueCurrent(isCurrentConnection, st, context),
                    () -> st.turns.snapshot().highWater() == order,
                    () -> targets.forEach(ref -> cancelTurn.accept(st, ref)),
                    () -> st.lease == null || st.lease.revalidate());
        }
    }

    private static boolean dialogueCurrent(
            Predicate<GatewayConnection> isCurrentConnection,
            GatewayConnection st,
            SessionContext context) {
        if (!isCurrentConnection.test(st) || st.closed || !st.dialogueNegotiated || !st.session.isOpen()) return false;
        if (st.conversationScoped) return st.activeConversation == context;
        // Text and speech may refresh request attributes within the same binding.
        var bound = st.ctx;
        return bound != null && context.sessionId().equals(bound.sessionId())
                && Objects.equals(context.attrs().get(BusinessDialogue.ATTR_CONNECTION),
                bound.attrs().get(BusinessDialogue.ATTR_CONNECTION));
    }

    private static boolean matchesBusinessTask(
            SessionContext context,
            SessionContext bound,
            DialogueEvent event) {
        return context != null && context.sessionId().equals(event.sessionId())
                && context.attrs().get(BusinessDialogue.ATTR_CONTEXT) instanceof BusinessContext input
                && input.businessTaskId().equals(event.businessTaskId())
                && Objects.equals(
                context.attrs().get(BusinessDialogue.ATTR_CONNECTION),
                bound.attrs().get(BusinessDialogue.ATTR_CONNECTION));
    }
}
