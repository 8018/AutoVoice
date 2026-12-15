package com.autovoice.server.gateway;

import com.autovoice.server.contracts.SessionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Serializes all protocol downlink writes for one or more WebSocket sessions. */
final class GatewayDownlink {
    static final String PENDING_TEXT = "正在处理，请稍候";
    private static final CloseStatus POLICY_CLOSE = new CloseStatus(4001, "policy violation");
    private static final Logger LOG = LoggerFactory.getLogger(GatewayDownlink.class);
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private final int bufferSizeLimit;
    private final java.util.function.Predicate<WebSocketSession> dialogueAllowed;
    private final Map<WebSocketSession, ConcurrentWebSocketSessionDecorator> sessions =
            new ConcurrentHashMap<>();

    /** Live connection authorization: negotiated capability, installed consumer and current output permit. */
    GatewayDownlink(java.util.function.Predicate<WebSocketSession> dialogueAllowed) {
        this(4 * 1024 * 1024, dialogueAllowed);
    }

    GatewayDownlink() {
        this(4 * 1024 * 1024);
    }

    GatewayDownlink(int bufferSizeLimit) {
        this(bufferSizeLimit, session -> false);
    }

    private final java.util.function.Predicate<WebSocketSession> operationCommands;

    GatewayDownlink(int bufferSizeLimit, java.util.function.Predicate<WebSocketSession> dialogueAllowed) {
        this(bufferSizeLimit, dialogueAllowed, session -> false);
    }

    GatewayDownlink(int bufferSizeLimit, java.util.function.Predicate<WebSocketSession> dialogueAllowed,
                    java.util.function.Predicate<WebSocketSession> operationCommands) {
        this.operationCommands = java.util.Objects.requireNonNull(operationCommands);
        this.bufferSizeLimit = Math.max(1, bufferSizeLimit);
        this.dialogueAllowed = java.util.Objects.requireNonNull(dialogueAllowed);
    }

    private WebSocketSession writable(WebSocketSession session) {
        return sessions.computeIfAbsent(session, key ->
                new ConcurrentWebSocketSessionDecorator(
                        key, SEND_TIME_LIMIT_MS, bufferSizeLimit));
    }

    void send(WebSocketSession session, String type, Map<String, Object> payload) {
        if (("reply".equals(type) && "dialogue".equals(payload.get("kind"))
                || "dialogue_event_result".equals(type)) && !dialogueAllowed.test(session)) {
            throw new IllegalStateException("business dialogue output is not authorized for this connection");
        }
        sendEncoded(session, type, GatewayCodec.encode(type, payload, operationCommands.test(session)));
    }

    void sendNavigation(WebSocketSession session, SessionContext context,
                        com.autovoice.server.contracts.NavigationTurns.Proposal proposal,
                        String segmentId, String requestId, boolean streamed) {
        sendEncoded(session, "navigation", GatewayCodec.navigationFrame(context, proposal, segmentId, requestId, streamed));
    }

    private void sendEncoded(WebSocketSession session, String type, String frame) {
        try {
            // Spring's raw WebSocketSession does not guarantee concurrent send safety.
            WebSocketSession writable = writable(session);
            if (writable.isOpen()) {
                writable.sendMessage(new TextMessage(frame));
            }
        } catch (IOException error) {
            throw new IllegalStateException("failed to send " + type + " message", error);
        }
    }

    void sendBinary(WebSocketSession session, byte[] bytes) {
        try {
            WebSocketSession writable = writable(session);
            if (writable.isOpen()) writable.sendMessage(new BinaryMessage(bytes));
        } catch (IOException error) {
            throw new IllegalStateException("failed to send audio chunk", error);
        }
    }

    void sendReply(WebSocketSession session, SegmentPipeline.SegmentResult result,
                   String segmentId) {
        sendReply(session, result, segmentId, null);
    }

    void sendReply(WebSocketSession session, SegmentPipeline.SegmentResult result,
                   String segmentId, String requestId) {
        sendReply(session, result, segmentId, requestId, null);
    }

    void sendReply(WebSocketSession session, SegmentPipeline.SegmentResult result,
                   String segmentId, String requestId, SessionContext context) {
        send(session, "reply", replyPayload(result, segmentId, requestId, context));
    }

    static Map<String,Object> replyPayload(SegmentPipeline.SegmentResult result, String segmentId,
                                            String requestId, SessionContext context) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putConversation(payload, context);
        if (result.asrText() != null && !result.asrText().isBlank()) {
            payload.put("asrText", result.asrText());
        }
        if (result.dialogue() != null) {
            payload.put("kind", "dialogue");
            payload.put("dialogue", result.dialogue());
        } else if (result.audio() != null) {
            payload.put("kind", "audio");
            payload.put("mime", result.mime());
            payload.put("dataBase64", Base64.getEncoder().encodeToString(result.audio()));
            if (result.speakText() != null && !result.speakText().isBlank()) {
                payload.put("speakText", result.speakText());
            }
            if (result.intent() != null) payload.put("intent", result.intent());
        } else if (result.intent() != null) {
            payload.put("kind", "action");
            payload.put("intent", result.intent());
            if (result.speakText() != null) payload.put("speakText", result.speakText());
        } else {
            payload.put("kind", "text");
            if (result.text() != null) payload.put("text", result.text());
            String speech = result.speakText();
            if (com.autovoice.server.contracts.Reply.supportsMarkdown(context) && result.text() != null) {
                payload.put("mime", "text/markdown");
                speech = MarkdownSpeech.plain(speech == null ? result.text() : speech);
            }
            if (speech != null) payload.put("speakText", speech);
        }
        if (segmentId != null) payload.put("segmentId", segmentId);
        if (requestId != null) payload.put("requestId", requestId);
        if (result.dialogue() == null && result.actionId() != null) {
            payload.put("actionId", result.actionId());
            // D14c:随回复下发支持窗口截止时刻(客户端据此明确拒绝过期动作)
            if (result.actionExpiresAtMs() > 0) {
                payload.put("actionExpiresAtMs", result.actionExpiresAtMs());
            }
        }
        return payload;
    }

    void sendPending(WebSocketSession session, String segmentId) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (segmentId != null) payload.put("segmentId", segmentId);
            payload.put("text", PENDING_TEXT);
            send(session, "pending", payload);
        } catch (RuntimeException error) {
            LOG.warn("pending downlink failed (session closing?): {}", error.getMessage());
        }
    }

    void sendError(WebSocketSession session, SessionContext context,
                   String code, String message, String segmentId) {
        sendError(session, context, code, message, segmentId, null);
    }

    void sendError(WebSocketSession session, SessionContext context,
                   String code, String message, String segmentId, String chatId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putErrorSession(payload, context);
        if (segmentId != null) payload.put("segmentId", segmentId);
        if (chatId != null) payload.put("chatId", chatId);
        payload.put("code", code);
        payload.put("message", message);
        send(session, "error", payload);
    }

    void sendTextError(WebSocketSession session, SessionContext context,
                       String code, String message, String segmentId, String requestId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putErrorSession(payload, context);
        payload.put("segmentId", segmentId);
        payload.put("requestId", requestId);
        payload.put("code", code);
        payload.put("message", message);
        send(session, "error", payload);
    }

    static void putConversation(Map<String, Object> payload, SessionContext context) {
        if (context != null && context.attrs().get("conversationId") instanceof String conversationId) {
            payload.put("conversationId", conversationId);
            payload.put("requestId", context.attrs().get("requestId"));
        }
    }

    private static void putErrorSession(Map<String, Object> payload, SessionContext context) {
        if (context == null) return;
        payload.put("sessionId", context.attrs().getOrDefault("transportSessionId", context.sessionId()));
        putConversation(payload, context);
    }

    void closePolicy(WebSocketSession session, String reason) {
        try {
            if (session.isOpen()) {
                session.close(new CloseStatus(POLICY_CLOSE.getCode(), reason));
            }
        } catch (IOException error) {
            LOG.warn("failed to close {}: {}", session.getId(), error.getMessage());
        }
    }

    void release(WebSocketSession session) {
        sessions.remove(session);
    }
}
