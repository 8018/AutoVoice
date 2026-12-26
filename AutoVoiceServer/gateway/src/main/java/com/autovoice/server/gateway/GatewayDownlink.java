package com.autovoice.server.gateway;

import com.autovoice.server.contracts.SessionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static com.autovoice.server.gateway.OutboundFrame.Claim;

/** Serializes all protocol downlink writes for one or more WebSocket sessions. */
final class GatewayDownlink {
    static final String PENDING_TEXT = "正在处理，请稍候";
    private static final CloseStatus POLICY_CLOSE = new CloseStatus(4001, "policy violation");
    private static final Logger LOG = LoggerFactory.getLogger(GatewayDownlink.class);
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private final int bufferSizeLimit;
    private final java.util.function.Predicate<WebSocketSession> dialogueAllowed;
    private final Map<WebSocketSession, WriterHandle> sessions;
    private final Binding binding;

    final GatewayDrain drain;

    private record Binding(WriterHandle handle, Object owner, OutboundFrame.WriteGuard guard,
                           Consumer<OutboundFrame.Result> receipt, boolean replacement) {}

    private GatewayDownlink(GatewayDownlink root, Binding binding) {
        this.binding = binding;
        drain = root.drain;
        sessions = root.sessions;
        dialogueAllowed = root.dialogueAllowed;
        bufferSizeLimit = root.bufferSizeLimit;
    }

    GatewayDownlink bind(WriterHandle handle, Object owner, OutboundFrame.WriteGuard guard,
                         Consumer<OutboundFrame.Result> receipt, boolean replacement) {
        return new GatewayDownlink(this, new Binding(handle, owner, guard, receipt, replacement));
    }

    GatewayDownlink guarded(WriterHandle handle, Object owner, BooleanSupplier live) {
        return bind(handle, owner, () -> live.getAsBoolean() ? Claim.SEND : Claim.DROP_STALE, ignored -> {}, false);
    }

    WriterHandle handle(WebSocketSession session) {
        var handle = sessions.get(session);
        if (handle == null) throw new IllegalStateException("unregistered connection");
        return handle;
    }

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

    GatewayDownlink(int bufferSizeLimit, java.util.function.Predicate<WebSocketSession> dialogueAllowed) {
        drain = new GatewayDrain();
        sessions = new ConcurrentHashMap<>();
        binding = null;
        this.bufferSizeLimit = Math.clamp(bufferSizeLimit, 1, 4 * 1024 * 1024);
        this.dialogueAllowed = java.util.Objects.requireNonNull(dialogueAllowed);
    }

    // A chat_finish from the peer also ends its binary target. Keep only this
    // marker in the writer, never a retired upstream chat session.
    static final class ChatOwner {
        volatile boolean finished;
    }

    static final class WriterHandle {
        final WebSocketSession session;
        final long epoch;
        final ConnectionWriter writer;
        private Object stream; // writer thread only
        private final AtomicLong revision = new AtomicLong();

        private Claim boundary(Object owner, String type) {
            if (stream instanceof ChatOwner chat && chat.finished && stream != owner) stream = null;
            switch (type) {
                case "audio_reply_start" -> {
                    if (stream != null || owner == null) return Claim.FAIL_CONNECTION;
                    stream = owner;
                }
                case "binary" -> {
                    if (stream == null || stream != owner) return Claim.FAIL_CONNECTION;
                }
                case "audio_reply_end" -> {
                    if (stream != null && stream != owner) return Claim.FAIL_CONNECTION;
                    stream = null; // navigation may be delivered without a binary head
                }
                case "error", "turn_terminal", "chat_speech_started" -> {
                    if (stream == owner) stream = null;
                }
                case "reply" -> {
                    if (stream != null && stream == owner) return Claim.FAIL_CONNECTION;
                }
            }
            return Claim.SEND;
        }

        WriterHandle(WebSocketSession session, long epoch, int limit, Consumer<WriterHandle> failed, GatewayDrain drain) {
            this.session = session;
            this.epoch = epoch;
            writer = new ConnectionWriter(epoch, limit, SEND_TIME_LIMIT_MS, System::nanoTime, this::send, (source, cause) -> {
                if (cause != ConnectionWriter.Cause.CLOSED) failed.accept(this);
            }, drain);
        }

        private void send(OutboundFrame frame) throws IOException {
            if (!session.isOpen()) throw new IOException("socket closed");
            var message = frame.binary() == null ? new TextMessage(frame.text()) : new BinaryMessage(frame.binary());
            var raw = WebSocketSessionDecorator.unwrap(session);
            var nativeSession = raw instanceof NativeWebSocketSession adapter
                    ? adapter.getNativeSession(jakarta.websocket.Session.class) : null;
            if (nativeSession == null) {
                session.sendMessage(message);
                return;
            }
            var properties = nativeSession.getUserProperties();
            withSendBudget(properties, writer.checkDeadline(), () -> session.sendMessage(message));
        }
    }

    @FunctionalInterface
    interface Send { void run() throws IOException; }

    // Closing a session may leave Tomcat's blocking BasicRemote write waiting for its own timeout.
    // Each frame has a different admission time, so restore the configured limit after each send.
    static void withSendBudget(Map<String, Object> properties, long nanos, Send send) throws IOException {
        if (nanos <= 0) throw new IOException("write deadline expired");
        String key = org.apache.tomcat.websocket.Constants.BLOCKING_SEND_TIMEOUT_PROPERTY;
        long millis = Math.ceilDiv(nanos, 1_000_000L);
        Object previous = properties.get(key);
        if (previous instanceof Long limit && limit > 0 && limit <= millis) {
            send.run();
            return;
        }
        properties.put(key, millis);
        try {
            send.run();
        } finally {
            if (previous == null) properties.remove(key, millis);
            else properties.replace(key, millis, previous);
        }
    }

    WriterHandle register(WebSocketSession session, long epoch) {
        return register(session, epoch, this::release);
    }

    synchronized WriterHandle register(WebSocketSession session, long epoch, Consumer<WriterHandle> failed) {
        if (sessions.containsKey(session)) throw new IllegalStateException("duplicate writer");
        var handle = new WriterHandle(session, epoch, bufferSizeLimit, failed, drain);
        sessions.put(session, handle);
        return handle;
    }

    boolean current(WriterHandle handle) {
        return sessions.get(handle.session) == handle && handle.writer.snapshot().cause() == null;
    }

    void release(WriterHandle handle) {
        handle.writer.invalidate(ConnectionWriter.Cause.CLOSED);
        sessions.remove(handle.session, handle);
    }

    int registrations() { return sessions.size(); }

    ConnectionWriter.Admission submit(WriterHandle handle, OutboundFrame frame) {
        if (sessions.get(handle.session) != handle) return ConnectionWriter.Admission.CLOSED;
        return handle.writer.tryEnqueue(frame);
    }

    private void write(WebSocketSession session, String type, String text, byte[] bytes, boolean dialogue) {
        var handle = binding == null ? handle(session) : binding.handle();
        if (handle.session != session) throw new IllegalStateException("wrong socket");
        Object owner = binding == null ? null : binding.owner();
        var kind = switch (type) {
            case "binary" -> OutboundFrame.Kind.BINARY;
            case "audio_reply_start" -> OutboundFrame.Kind.STREAM_START;
            case "audio_reply_end" -> OutboundFrame.Kind.STREAM_END;
            case "reply" -> OutboundFrame.Kind.REPLY;
            case "turn_terminal" -> OutboundFrame.Kind.CONTROL;
            case "dialogue_event_result" -> OutboundFrame.Kind.ACK;
            case "pending" -> owner == null ? OutboundFrame.Kind.OTHER : OutboundFrame.Kind.PENDING;
            default -> OutboundFrame.Kind.OTHER;
        };
        var frame = new OutboundFrame(handle.epoch, kind, owner, handle.revision.incrementAndGet(),
                text, bytes, () -> {
                    if (!current(handle)) return Claim.DROP_STALE;
                    Claim claim = binding == null ? Claim.SEND : binding.guard().claimForWrite();
                    if (claim != Claim.SEND) return claim;
                    if (dialogue && !dialogueAllowed.test(session)) return Claim.FAIL_CONNECTION;
                    return handle.boundary(owner, type);
                }, binding == null ? ignored -> {} : binding.receipt());
        if (binding != null && binding.replacement()) handle.writer.replaceTerminal(frame);
        else submit(handle, frame); // required frame overflow invalidates this writer
    }

    boolean sendTts(WriterHandle handle, SessionContext context, String segmentId, Map<String,Object> payload) {
        if (!current(handle)) return false;
        var frame = ttsFrame(handle, "tts_response", payload);
        long size = frame.encodedBytes();
        synchronized (handle.writer) {
            if (!current(handle)) return false;
            if (size <= bufferSizeLimit - handle.writer.snapshot().bytes()) {
                return submit(handle, frame) == ConnectionWriter.Admission.ACCEPTED;
            }
        }
        ttsError(handle, context, segmentId, "DOWNLINK_OVERLOADED", "downlink budget exhausted");
        return false;
    }

    void ttsError(WriterHandle handle, SessionContext context, String segmentId, String code, String message) {
        if (!current(handle)) return;
        Map<String,Object> payload = new LinkedHashMap<>();
        putErrorSession(payload, context);
        if (segmentId != null) payload.put("segmentId", segmentId);
        payload.put("code", code);
        payload.put("message", message);
        submit(handle, ttsFrame(handle, "error", payload)); // FULL invalidates the writer
    }

    private OutboundFrame ttsFrame(WriterHandle handle, String type, Map<String,Object> payload) {
        return new OutboundFrame(handle.epoch, OutboundFrame.Kind.OTHER, null, 0,
                GatewayCodec.encode(type, payload), null,
                () -> current(handle) ? Claim.SEND : Claim.DROP_STALE, result -> {});
    }

    void send(WebSocketSession session, String type, Map<String, Object> payload) {
        boolean dialogue = ("reply".equals(type) && "dialogue".equals(payload.get("kind"))
                || "dialogue_event_result".equals(type));
        if (dialogue && !dialogueAllowed.test(session)) {
            throw new IllegalStateException("business dialogue output is not authorized for this connection");
        }
        write(session, type, GatewayCodec.encode(type, payload), null, dialogue);
    }

    void sendTerminal(WebSocketSession session, TurnRef ref, TurnCompletion.Outcome outcome) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("utteranceId", ref.utteranceId());
        payload.put("segmentId", ref.segmentId());
        if (ref.requestId() != null) payload.put("requestId", ref.requestId());
        payload.put("reason", outcome.name());
        send(session, "turn_terminal", payload);
    }

    void sendNavigation(WebSocketSession session, SessionContext context,
                        com.autovoice.server.contracts.dialogue.Reply.NavigationProposal proposal,
                        String segmentId, String requestId, boolean streamed) {
        write(session, streamed ? "audio_reply_end" : "reply", GatewayCodec.navigationFrame(context, proposal, segmentId, requestId, streamed), null, false);
    }

    void sendBinary(WebSocketSession session, byte[] bytes) {
        write(session, "binary", null, bytes, false);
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
            if (com.autovoice.server.contracts.dialogue.Reply.supportsMarkdown(context) && result.text() != null) {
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

    void rejectInput(GatewayConnection st, SessionContext context, String code, String message,
                     String segment, String request, boolean text) {
        if (st.ownsCorrelation(segment, request)) {
            sendError(st.session, context, code, message, null);
        } else if (text) {
            sendTextError(st.session, context, code, message, segment, request);
        } else {
            sendError(st.session, context, code, message, segment);
        }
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
        } catch (IOException | RuntimeException error) {
            LOG.warn("failed to close {}: {}", session.getId(), error.getMessage());
        }
    }
}
