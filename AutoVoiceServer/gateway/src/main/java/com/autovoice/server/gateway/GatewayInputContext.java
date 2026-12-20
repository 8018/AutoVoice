package com.autovoice.server.gateway;

import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.BusinessContext;
import com.autovoice.server.contracts.NavigationTurns;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.TaskContext;
import com.autovoice.server.contracts.TurnContext;
import com.autovoice.server.safety.ContentSafety;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;

/**
 * 轮次输入上下文解析：把 audio_start / text_request 的协议字段冻结为本轮专属的
 * {@link SessionContext}（请求记忆、turn context、会话作用域与业务对话上下文）。
 *
 * <p>校验失败沿用原有错误码并直接下发 error，不更改已有轮次。</p>
 */
final class GatewayInputContext {

    private final GatewayDownlink downlink;
    private final BusinessDialogue businessDialogue;

    GatewayInputContext(GatewayDownlink downlink, BusinessDialogue businessDialogue) {
        this.downlink = downlink;
        this.businessDialogue = businessDialogue;
    }

    record Resolved(SessionContext context, SessionContext newScope) {}

    SessionContext resolve(GatewayConnection st, Map<String,Object> payload, boolean text) {
        var resolved = prepare(st, payload, text);
        if (resolved == null) return null;
        settle(st, resolved, true);
        return resolved.context();
    }

    Resolved prepare(GatewayConnection st, Map<String,Object> payload, boolean text) {
        SessionContext context = st.ctx;
        SessionContext newScope = null;
        String error = null;
        RequestMemory memory = null;
        if (st.requestMemory) {
            try {
                if (!(payload.get("conversationId") instanceof String scope) || !(payload.get("requestId") instanceof String request))
                    throw new IllegalArgumentException("missing request scope");
                memory = RequestMemory.parse(payload.get("requestMemory"), scope, request);
            } catch (IllegalArgumentException invalid) {
                error = "INVALID_REQUEST";
            }
        } else if (payload.containsKey("requestMemory")) {
            error = "UNSUPPORTED_CAPABILITY";
        }
        TurnContext turn = null;
        if (payload.containsKey(TurnContext.FIELD)) {
            if (!st.turnContext) error = "UNSUPPORTED_CAPABILITY";
            else if (!context.sessionId().equals(payload.get("sessionId"))) error = "BAD_SESSION";
            else {
                try { turn = TurnContext.parse(payload.get(TurnContext.FIELD), payload.get("utteranceId")); }
                catch (IllegalArgumentException invalid) { error = "INVALID_REQUEST"; }
            }
        }
        if (error == null && st.conversationScoped) {
            if (!context.sessionId().equals(payload.get("sessionId"))) error = "BAD_SESSION";
            else if (!(payload.get("conversationId") instanceof String conversationId) || !validScopeId(conversationId)
                    || !(payload.get("requestId") instanceof String requestId) || !validScopeId(requestId)) {
                error = "INVALID_REQUEST";
            } else {
                // The registry issued this transport session to its owner. A client-selected
                // conversation name alone can never name a provider memory partition.
                String key = context.sessionId() + "\u0000" + conversationId;
                String partition = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
                context = new SessionContext(partition, context.language(), context.attrs(), context.owner(),
                        "", context.createdAtMs(), context.lastActiveAtMs(), context.expiresAtMs())
                        .withAttr("transportSessionId", context.sessionId())
                        .withAttr("conversationId", conversationId);
                if (st.dialogueNegotiated) {
                    synchronized (st.scopeLock) {
                        if (st.closed) return null;
                        if (st.activeConversation == null || !partition.equals(st.activeConversation.sessionId())) {
                            newScope = businessDialogue.connect(context, UUID.randomUUID().toString());
                            context = newScope;
                        } else context = st.activeConversation;
                    }
                }
                context = context.withAttr("requestId", requestId).withAttr("requestMemory", memory);
            }
        } else if (!st.conversationScoped && payload.containsKey("conversationId")) {
            error = "UNSUPPORTED_CAPABILITY";
        }
        BusinessContext input = null;
        if (payload.containsKey("businessContext")) {
            if (!st.dialogueNegotiated) error = "UNSUPPORTED_CAPABILITY";
            else {
                try { input = BusinessContext.parse(payload.get("businessContext")); }
                catch (IllegalArgumentException invalid) { error = "INVALID_REQUEST"; }
            }
        }
        if (st.dialogueNegotiated) {
            if (!st.ctx.sessionId().equals(payload.get("sessionId"))) error = "BAD_SESSION";
            if (error == null) {
                var status = businessDialogue.validateInput(context, input);
                if (status != BusinessDialogue.InputStatus.ACCEPTED) error = status.name();
            }
        }
        if (error != null) {
            if (newScope != null) businessDialogue.disconnect(newScope);
            if (text) downlink.sendTextError(st.session,context,error,"business input context rejected",stringValue(payload.get("segmentId")),stringValue(payload.get("requestId")));
            else {
                downlink.sendError(st.session,context,error,"business input context rejected",stringValue(payload.get("segmentId")));
            }
            return null;
        }
        context=context.withAttr(BusinessDialogue.ATTR_CONTEXT,input);
        if (st.navigation.proposals()) context = context.withAttr(NavigationTurns.INPUT,
                GatewayCodec.navigationInput(text ? "text_request" : "audio_start",payload));
        if (turn != null) {
            context = context.withAttr(TurnContext.FIELD, turn);
            if (st.navigationEdit) context = context.withAttr(TurnContext.EDIT, true);
        }
        if (st.taskContext) {
            Map<String, Map<String, Object>> active = new LinkedHashMap<>();
            st.taskContexts.snapshot().forEach((id, snapshot) -> {
                if (ContentSafety.blockedPayload(snapshot.context())) return;
                active.put(id, Map.of(
                        "domain", snapshot.domain(),
                        "ver", snapshot.ver(),
                        "context", snapshot.context()));
            });
            if (!active.isEmpty()) context = context.withAttr(TaskContext.FIELD, active);
        }
        return new Resolved(ContentSafety.cleanMemory(context), newScope);
    }

    // A tentative scope must never replace the active dialogue on BUSY or invalid input.
    void settle(GatewayConnection st, Resolved resolved, boolean accepted) {
        if (resolved.newScope() == null) return;
        synchronized (st.scopeLock) {
            if (!accepted || st.closed) businessDialogue.disconnect(resolved.newScope());
            else {
                if (st.activeConversation != null) businessDialogue.disconnect(st.activeConversation);
                st.activeConversation = resolved.newScope();
            }
        }
    }

    private static boolean validScopeId(String value) {
        return !value.isBlank() && value.length() <= 128 && value.chars().noneMatch(Character::isISOControl);
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }
}
