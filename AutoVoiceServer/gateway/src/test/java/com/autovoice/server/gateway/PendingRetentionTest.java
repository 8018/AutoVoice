package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.BinaryMessage;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class PendingRetentionTest {
    private static final class StubSession implements WebSocketSession {
        final List<WebSocketMessage<?>> sent = Collections.synchronizedList(new ArrayList<>());
        volatile CloseStatus closeStatus;

        @Override public String getId() { return "ws-" + System.identityHashCode(this); }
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
        @Override public boolean isOpen() { return true; }
        @Override public void sendMessage(WebSocketMessage<?> message) throws IOException {
            sent.add(message);
        }
        @Override public void close() throws IOException { close(CloseStatus.NORMAL); }
        @Override public void close(CloseStatus status) throws IOException { this.closeStatus = status; }
    }
    private static String audioStartWithUtteranceId(String sessionId, String segmentId, String utteranceId) {
        return "{\"type\":\"audio_start\",\"payload\":{\"sessionId\":\"" + sessionId
                + "\",\"sampleRate\":16000,\"channels\":1,\"encoding\":\"pcm_s16le\""
                + ",\"segmentId\":\"" + segmentId + "\",\"utteranceId\":\"" + utteranceId + "\"}}";
    }

    private static String audioEnd(String sessionId) {
        return "{\"type\":\"audio_end\",\"payload\":{\"sessionId\":\"" + sessionId + "\",\"durationMs\":640}}";
    }

    private static String turnCommit(String segmentId, String utteranceId) {
        return "{\"type\":\"turn_commit\",\"payload\":{\"segmentId\":\"" + segmentId
                + "\",\"utteranceId\":\"" + utteranceId + "\"}}";
    }
    private static class HeldTurn implements OnlineSpeechProvider {
        final CountDownLatch started = new CountDownLatch(1);
        final CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>();

        final java.lang.ref.ReferenceQueue<Object> queue = new java.lang.ref.ReferenceQueue<>();
        java.lang.ref.WeakReference<byte[]> pcmRef;
        byte[] control;
        public String id() { return "pending"; }
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
            if (!uid.equals("hold")) return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("ok"), ""));
            control = pcm;
            pcmRef = new java.lang.ref.WeakReference<>(pcm, queue);
            started.countDown();
            return pending;
        }
    }
    private static void capture(VoiceGatewayHandler h, StubSession s, String sid, String uid) {
        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-" + uid, uid)));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
    }

    private static void send(VoiceGatewayHandler h, StubSession s, String message) {
        h.handleMessage(s, new TextMessage(message));
    }

    private static String init(VoiceGatewayHandler h, StubSession s) throws Exception {
        h.afterConnectionEstablished(s);
        send(h, s, """
                {"type":"hello","payload":{"client":"lab","protocolVersion":"1.2","capabilities":["turn_terminal_v1","markdown_reply","news_stream_v1"]}}
                """);
        await(s, "ready");
        return new ObjectMapper().readTree((String) s.sent.getFirst().getPayload()).at("/payload/sessionId").asText();
    }

    private static void await(StubSession s, String needle) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < end) {
            synchronized (s.sent) {
                if (s.sent.stream().anyMatch(x -> x.getPayload().toString().contains(needle))) return;
            }
            Thread.sleep(1);
        }
        fail("missing " + needle + " " + s.sent);
    }

    private static VoiceGatewayHandler handler(OnlineSpeechProvider provider, long timeout, boolean news) {
        return new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                NluService.NONE, new SessionRegistry(),
                GatewayOptions.builder().newsEnabled(news).safetyTimeoutMs(timeout).turnTerminalEnabled(true).build());
    }

    private static String cancel(String id) {
        return """
                {"type":"cancel_turn","payload":{"segmentId":"seg-%s","reason":"user"}}
                """.formatted(id);
    }

    @Test void oldCleanupCannotReachResumedOperation() throws Exception {
        overlap(true);
        overlap(false);
    }

    private void overlap(boolean pauseCleanup) throws Exception {
        var oldBound = new CountDownLatch(1);
        var nextBound = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var oldCancels = new java.util.concurrent.atomic.AtomicInteger();
        var nextCancels = new java.util.concurrent.atomic.AtomicInteger();
        var nextResult = new CompletableFuture<OnlineSpeechResult>();
        var provider = new HeldTurn() {
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx,
                    String uid, com.autovoice.server.businesscatalog.speech.OnlineAudioSink audio,
                    com.autovoice.server.contracts.OnlineAsrSink asr) {
                if (oldBound.getCount() == 0) {
                    com.autovoice.server.businesscatalog.speech.OperationSink.bind(audio, nextCancels::incrementAndGet);
                    nextBound.countDown();
                    return nextResult;
                }
                com.autovoice.server.businesscatalog.speech.OperationSink.bind(audio, () -> {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    oldCancels.incrementAndGet();
                });
                oldBound.countDown();
                return pending;
            }
            @Override public void cancel(SessionContext ctx, String uid) { fail("ambiguous cancellation"); }
        };
        try (var h = handler(provider, 10000, false)) {
            var old = new StubSession();
            var next = new StubSession();
            String sid = init(h, old);
            capture(h, old, sid, "hold");
            send(h, old, audioEnd(sid));
            assertTrue(oldBound.await(3, TimeUnit.SECONDS));
            h.afterConnectionEstablished(next);
            send(h, next, """
                    {"type":"hello","payload":{"client":"lab","protocolVersion":"1.1","sessionId":"%s"}}
                    """.formatted(sid));
            await(next, "ready");
            assertEquals(sid, new ObjectMapper().readTree((String) next.sent.getFirst().getPayload())
                    .at("/payload/sessionId").asText());
            Runnable close = () -> h.afterConnectionClosed(old, CloseStatus.NORMAL);
            var closing = pauseCleanup ? CompletableFuture.runAsync(close) : null;
            if (pauseCleanup) assertTrue(entered.await(3, TimeUnit.SECONDS));
            send(h, next, audioStartWithUtteranceId(sid, pauseCleanup ? "seg-hold" : "seg-2", "hold"));
            h.handleMessage(next, new BinaryMessage(new byte[]{2}));
            send(h, next, audioEnd(sid));
            assertTrue(nextBound.await(3, TimeUnit.SECONDS));
            release.countDown();
            if (closing != null) closing.get(3, TimeUnit.SECONDS);
            else close.run();
            close.run();
            assertEquals(1, oldCancels.get());
            assertEquals(0, nextCancels.get());
            nextResult.complete(new OnlineSpeechResult(Reply.ofText("active"), ""));
            await(next, "\"reply\"");
            provider.pending.complete(new OnlineSpeechResult(Reply.ofText("late"), ""));
            synchronized (next.sent) {
                assertEquals(1, next.sent.stream().filter(m -> m.getPayload().toString().contains("\"reply\"")).count());
            }
        } finally { release.countDown(); }
    }

    @Test void lateRegistrationOnlyCancelsTheRevokedOperation() {
        var old = new GatewayConnection.Operations();
        var next = new GatewayConnection.Operations();
        var held = new CompletableFuture<>();
        var active = new CompletableFuture<>();
        old.cancel();
        next.bind(() -> active.cancel(true));
        old.bind(() -> held.cancel(true));
        old.cancel();
        assertTrue(held.isCancelled());
        assertFalse(active.isDone());
    }

    @ParameterizedTest(name = "{displayName} news={0}")
    @ValueSource(booleans = {false, true})
    void cancel(boolean news) throws Exception { verify("cancel", news); }

    @ParameterizedTest(name = "{displayName} news={0}")
    @ValueSource(booleans = {false, true})
    void replace(boolean news) throws Exception { verify("replace", news); }

    @ParameterizedTest(name = "{displayName} news={0}")
    @ValueSource(booleans = {false, true})
    void timeout(boolean news) throws Exception { verify("timeout", news); }

    @ParameterizedTest(name = "{displayName} news={0}")
    @ValueSource(booleans = {false, true})
    void disconnect(boolean news) throws Exception { verify("disconnect", news); }

    private void verify(String mode, boolean news) throws Exception {
        var provider = new HeldTurn();
        try (var h = handler(provider, mode.equals("timeout") ? 800 : 10000, news)) {
            var s = new StubSession();
            var connection = exercise(h, s, provider, mode, news);
            System.gc();
            assertNotNull(provider.pcmRef.get());
            provider.control = null;
            if (!mode.equals("disconnect")) {
                for (int i = 0; i < 40 && !provider.pcmRef.refersTo(null); i++) {
                    System.gc();
                    provider.queue.remove(50);
                }
                assertTrue(provider.pcmRef.refersTo(null), "PCM retained while connected");
                h.afterConnectionClosed(s, CloseStatus.NORMAL);
            }
            int count = s.sent.size();
            for (int i = 0; i < 40 && (!connection.refersTo(null) || !provider.pcmRef.refersTo(null)); i++) {
                System.gc();
                provider.queue.remove(50);
            }
            assertTrue(provider.pcmRef.refersTo(null), "PCM retained");
            assertNull(connection.get(), "closed connection retained");
            assertFalse(provider.pending.isDone());
            assertTrue(provider.pending.complete(new OnlineSpeechResult(Reply.ofText("late"), "hello")));
            assertEquals(count, s.sent.size());
        }
    }

    private java.lang.ref.WeakReference<GatewayConnection> exercise(
            VoiceGatewayHandler h, StubSession s, HeldTurn provider, String mode, boolean news) throws Exception {
        var sid = init(h, s);
        capture(h, s, sid, "hold");
        h.handleMessage(s, new BinaryMessage(new byte[32000]));
        send(h, s, audioEnd(sid));
        assertTrue(provider.started.await(3, TimeUnit.SECONDS));
        var st = h.handshake().connection(s);
        assertEquals(news, st.newsEnabled);
        switch (mode) {
            case "cancel" -> send(h, s, cancel("hold"));
            case "replace" -> {
                capture(h, s, sid, "next");
                send(h, s, turnCommit("seg-next", "next"));
                send(h, s, audioEnd(sid));
                await(s, "\"reply\"");
            }
            case "timeout" -> await(s, "seg-hold");
        }
        if (!mode.equals("disconnect")) {
            st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
        } else {
            h.afterConnectionClosed(s, CloseStatus.NORMAL);
            assertTrue(st.connExecutor.awaitTermination(3, TimeUnit.SECONDS));
        }
        return new java.lang.ref.WeakReference<>(st, provider.queue);
    }
}
