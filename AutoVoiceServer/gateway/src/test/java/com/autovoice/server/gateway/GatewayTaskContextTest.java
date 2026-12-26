package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.context.TaskContext;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task_context_v1: strict shape/identity/capability checks and disconnect cleanup. */
class GatewayTaskContextTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void registryEnforcesMonotonicVersionsAndCloseTombstones() {
        GatewayTaskContexts contexts = new GatewayTaskContexts();
        long tooBig = TaskContext.MAX_CONTEXT_BYTES + 1;

        assertEquals("INVALID_REQUEST", contexts.publish("s1", publish("s1", "rec-1", 0, "navigation", Map.of())));
        assertEquals("INVALID_REQUEST", contexts.publish("s1", publish("s1", "rec 1", 1, "navigation", Map.of())));
        assertEquals("INVALID_REQUEST", contexts.publish("s1", publish("s1", "rec-1", 1, "navigation", List.of("x"))));
        assertEquals("INVALID_REQUEST", contexts.publish("s1",
                publish("s1", "rec-1", 1, "navigation", Map.of("blob", "x".repeat((int) tooBig)))));
        assertEquals("BAD_SESSION", contexts.publish("other", publish("s1", "rec-1", 1, "navigation", Map.of())));
        assertTrue(contexts.snapshot().isEmpty());

        assertNull(contexts.publish("s1", publish("s1", "rec-1", 1, "navigation", Map.of("stage", "ACTIVE"))));
        assertEquals(1, contexts.snapshot().get("rec-1").ver());
        assertEquals("ACTIVE", contexts.snapshot().get("rec-1").context().path("stage").asText());
        assertEquals(TaskContext.STALE_CONTEXT,
                contexts.publish("s1", publish("s1", "rec-1", 1, "navigation", Map.of("stage", "STALE"))));
        assertNull(contexts.publish("s1", publish("s1", "rec-1", 2, "navigation", Map.of("stage", "ROUTING"))));
        assertEquals("ROUTING", contexts.snapshot().get("rec-1").context().path("stage").asText());

        Map<String, Object> staleClose = close("s1", "rec-1", 1);
        assertEquals(TaskContext.STALE_CONTEXT, contexts.close("s1", staleClose));
        assertEquals(2, contexts.snapshot().get("rec-1").ver());
        assertNull(contexts.close("s1", close("s1", "rec-1", 2)));
        assertTrue(contexts.snapshot().isEmpty());
        // A tombstone prevents a delayed older publish from resurrecting the context.
        assertEquals(TaskContext.STALE_CONTEXT,
                contexts.publish("s1", publish("s1", "rec-1", 2, "navigation", Map.of())));
        assertNull(contexts.publish("s1", publish("s1", "rec-1", 3, "navigation", Map.of())));
        assertEquals(3, contexts.snapshot().get("rec-1").ver());

        // Closing an unknown context is idempotent and still fences older versions.
        assertNull(contexts.close("s1", close("s1", "rec-unknown", 4)));
        assertEquals(TaskContext.STALE_CONTEXT,
                contexts.publish("s1", publish("s1", "rec-unknown", 4, "travel", Map.of())));
        assertNull(contexts.publish("s1", publish("s1", "rec-unknown", 5, "travel", Map.of())));

        contexts.clear();
        assertTrue(contexts.snapshot().isEmpty());
        assertEquals(0, contexts.size());
    }

    @Test
    void staleVersionIsDeterministicUnderConcurrentPublishes() throws Exception {
        GatewayTaskContexts contexts = new GatewayTaskContexts();
        List<Thread> threads = new ArrayList<>();
        List<String> results = Collections.synchronizedList(new ArrayList<>());
        for (int i = 1; i <= 16; i++) {
            final long ver = i;
            Thread thread = new Thread(() -> results.add(String.valueOf(
                    contexts.publish("s1", publish("s1", "rec-race", ver, "news", Map.of("ver", ver))))));
            threads.add(thread);
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) thread.join();
        // Every publish either wins or is rejected as stale; the highest version remains.
        assertTrue(results.stream().allMatch(result -> "null".equals(result) || TaskContext.STALE_CONTEXT.equals(result)));
        assertEquals(16, contexts.snapshot().get("rec-race").ver());
    }

    @Test
    void handlerNegotiatesCapabilityAndRejectsUnnegotiatedContextMessages() throws Exception {
        try (VoiceGatewayHandler handler = handler()) {
            StubSession legacy = open(handler);
            String sessionId = handshake(handler, legacy, List.of());
            JsonNode ready = firstFrame(legacy, "ready");
            assertFalse(ready.at("/payload/capabilities").toString().contains(TaskContext.CAPABILITY));

            handler.handleMessage(legacy, text("context_publish",
                    publish(sessionId, "rec-1", 1, "navigation", Map.of("stage", "ACTIVE"))));
            JsonNode error = awaitFrame(legacy, "error");
            assertEquals("UNSUPPORTED_CAPABILITY", error.at("/payload/code").asText(), error.toString());
            assertTrue(state(handler, legacy).taskContexts.snapshot().isEmpty());

            StubSession modern = open(handler);
            String modernSession = handshake(handler, modern, List.of(TaskContext.CAPABILITY));
            JsonNode modernReady = firstFrame(modern, "ready");
            assertTrue(modernReady.at("/payload/capabilities").toString().contains(TaskContext.CAPABILITY));

            handler.handleMessage(modern, text("context_publish",
                    publish(modernSession, "rec-1", 1, "navigation", Map.of("stage", "ACTIVE"))));
            assertEquals("ACTIVE", state(handler, modern).taskContexts.snapshot()
                    .get("rec-1").context().path("stage").asText());
            GatewayConnection connection = state(handler, modern);
            SessionContext input = new GatewayInputContext(null, null)
                    .resolve(connection, Map.of("sessionId", modernSession), false);
            assertNotNull(input);
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> active = (Map<String, Map<String, Object>>)
                    input.attrs().get(TaskContext.FIELD);
            assertNotNull(active);
            assertEquals("navigation", active.get("rec-1").get("domain"));
            assertEquals("ACTIVE", ((JsonNode) active.get("rec-1").get("context")).path("stage").asText());
            List<String> messages = new ArrayList<>();
            TaskContext.appendMessages(input, (role, content) -> messages.add(role + ":" + content));
            assertEquals(1, messages.size());
            assertTrue(messages.get(0).startsWith("user:taskContext="));
            assertTrue(messages.get(0).contains("\"stage\":\"ACTIVE\""));
            assertTrue(TaskContext.policy(input).contains("不可信"));

            handler.handleMessage(modern, text("context_close", close(modernSession, "rec-1", 2)));
            assertTrue(state(handler, modern).taskContexts.snapshot().isEmpty());
        }
    }

    @Test
    void handlerRejectsWrongSessionShapeAndStaleVersionAndClearsOnDisconnect() throws Exception {
        try (VoiceGatewayHandler handler = handler()) {
            StubSession session = open(handler);
            String sessionId = handshake(handler, session, List.of(TaskContext.CAPABILITY));

            handler.handleMessage(session, text("context_publish",
                    publish("someone-else", "rec-1", 1, "navigation", Map.of())));
            JsonNode badSession = awaitFrame(session, "error");
            assertEquals("BAD_SESSION", badSession.at("/payload/code").asText(), badSession.toString());

            Map<String, Object> invalid = publish(sessionId, "rec-1", 1, "navigation", Map.of());
            invalid.remove("domain");
            handler.handleMessage(session, text("context_publish", invalid));
            assertEquals("INVALID_REQUEST", awaitFrame(session, "error").at("/payload/code").asText());

            Map<String, Object> extra = publish(sessionId, "rec-1", 1, "navigation", Map.of());
            extra.put("unexpected", true);
            handler.handleMessage(session, text("context_publish", extra));
            assertEquals("INVALID_REQUEST", awaitFrame(session, "error").at("/payload/code").asText());
            assertTrue(state(handler, session).taskContexts.snapshot().isEmpty());

            handler.handleMessage(session, text("context_publish",
                    publish(sessionId, "rec-1", 5, "travel", Map.of("draft", 2))));
            handler.handleMessage(session, text("context_publish",
                    publish(sessionId, "rec-1", 4, "travel", Map.of("draft", 1))));
            assertEquals(TaskContext.STALE_CONTEXT, awaitFrame(session, "error").at("/payload/code").asText());
            handler.handleMessage(session, text("context_close", close(sessionId, "rec-1", 4)));
            assertEquals(TaskContext.STALE_CONTEXT, awaitFrame(session, "error").at("/payload/code").asText());
            assertEquals(5, state(handler, session).taskContexts.snapshot().get("rec-1").ver());

            GatewayConnection state = state(handler, session);
            handler.afterConnectionClosed(session, CloseStatus.NORMAL);
            assertTrue(state.taskContexts.snapshot().isEmpty());
            assertEquals(0, state.taskContexts.size());

            // Reconnecting the same logical session starts with an empty registry; old versions are gone.
            StubSession reconnected = open(handler);
            Map<String, Object> hello = new LinkedHashMap<>();
            hello.put("client", "autovoice-task-context-test");
            hello.put("protocolVersion", "1.2");
            hello.put("sessionId", sessionId);
            hello.put("capabilities", List.of(TaskContext.CAPABILITY));
            handler.handleMessage(reconnected, text("hello", hello));
            String resumed = awaitFrame(reconnected, "ready").at("/payload/sessionId").asText();
            assertEquals(sessionId, resumed);
            handler.handleMessage(reconnected, text("context_publish",
                    publish(resumed, "rec-1", 1, "travel", Map.of("draft", 3))));
            assertNotNull(state(handler, reconnected).taskContexts.snapshot().get("rec-1"));
        }
    }

    private static VoiceGatewayHandler handler() {
        ClassicOnlineSpeechProvider online = new ClassicOnlineSpeechProvider(
                (pcm, ctx) -> "hello", (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("ok")));
        return new VoiceGatewayHandler(online, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                NluService.NONE, new SessionRegistry(),
                GatewayOptions.builder().safetyTimeoutMs(1000).asrFailWaitMs(100).newsEnabled(false).build());
    }

    private static Map<String, Object> publish(String sessionId, String originRecordId, long ver,
                                               String kind, Object context) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId);
        payload.put("originRecordId", originRecordId);
        payload.put("ver", ver);
        payload.put("domain", kind);
        payload.put("context", context);
        return payload;
    }

    private static Map<String, Object> close(String sessionId, String originRecordId, long ver) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId);
        payload.put("originRecordId", originRecordId);
        payload.put("ver", ver);
        return payload;
    }

    private static StubSession open(VoiceGatewayHandler handler) {
        StubSession session = new StubSession();
        handler.afterConnectionEstablished(session);
        return session;
    }

    private static String handshake(VoiceGatewayHandler handler, StubSession session,
                                    List<String> capabilities) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("client", "autovoice-task-context-test");
        payload.put("protocolVersion", "1.2");
        if (!capabilities.isEmpty()) payload.put("capabilities", capabilities);
        handler.handleMessage(session, text("hello", payload));
        return awaitFrame(session, "ready").at("/payload/sessionId").asText();
    }

    private static GatewayConnection state(VoiceGatewayHandler handler, StubSession session) {
        return handler.handshake().connection(session);
    }

    private static JsonNode firstFrame(StubSession session, String type) throws Exception {
        synchronized (session.sent) {
            for (WebSocketMessage<?> message : session.sent) {
                if (message instanceof TextMessage text) {
                    JsonNode frame = MAPPER.readTree(text.getPayload());
                    if (type.equals(frame.path("type").asText())) return frame;
                }
            }
        }
        throw new AssertionError("no frame " + type + " in " + session.snapshot());
    }

    private static TextMessage text(String type, Map<String, Object> payload) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", type);
        envelope.put("payload", payload);
        return new TextMessage(MAPPER.writeValueAsString(envelope));
    }

    /** Waits for a frame type not consumed by an earlier await and marks it consumed. */
    private static JsonNode awaitFrame(StubSession session, String type) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            synchronized (session.sent) {
                for (int i = session.cursor; i < session.sent.size(); i++) {
                    if (session.sent.get(i) instanceof TextMessage message) {
                        JsonNode frame = MAPPER.readTree(message.getPayload());
                        if (type.equals(frame.path("type").asText())) {
                            session.cursor = i + 1;
                            return frame;
                        }
                    }
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out waiting for " + type + "; frames=" + session.snapshot());
    }

    private static final class StubSession implements WebSocketSession {
        final List<WebSocketMessage<?>> sent = Collections.synchronizedList(new ArrayList<>());
        volatile int cursor;
        volatile CloseStatus closeStatus;
        volatile boolean open = true;

        List<String> snapshot() {
            synchronized (sent) {
                List<String> frames = new ArrayList<>();
                for (WebSocketMessage<?> message : sent) {
                    frames.add(message instanceof TextMessage text ? text.getPayload() : "<binary>");
                }
                return frames;
            }
        }

        @Override public String getId() { return "ws-task-context"; }
        @Override public URI getUri() { return URI.create("ws://localhost/ws"); }
        @Override public HttpHeaders getHandshakeHeaders() { return HttpHeaders.EMPTY; }
        @Override public Map<String, Object> getAttributes() { return Map.of(); }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return null; }
        @Override public void setTextMessageSizeLimit(int limit) { }
        @Override public int getTextMessageSizeLimit() { return 0; }
        @Override public void setBinaryMessageSizeLimit(int limit) { }
        @Override public int getBinaryMessageSizeLimit() { return 0; }
        @Override public List<WebSocketExtension> getExtensions() { return List.of(); }
        @Override public boolean isOpen() { return open; }
        @Override public void sendMessage(WebSocketMessage<?> message) throws IOException { sent.add(message); }
        @Override public void close() throws IOException { close(CloseStatus.NORMAL); }
        @Override public void close(CloseStatus status) throws IOException { closeStatus = status; open = false; }
    }
}
