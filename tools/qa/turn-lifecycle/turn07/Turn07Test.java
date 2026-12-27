package com.autovoice.server.gateway;

import com.autovoice.server.contracts.*;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.asr.*;
import com.autovoice.server.contracts.dialogue.*;
import com.autovoice.server.businesscatalog.speech.*;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class Turn07Test {
    record Client(StubSession socket, String sid, String token) {}

    private Client connect(VoiceGatewayHandler h, String device, Client prior, boolean negotiated) throws Exception {
        var socket = open(h);
        var hello = parse(terminalHello(negotiated));
        var body = (ObjectNode) hello.get("payload");
        body.put("deviceId", device).put("authToken", "fixture-" + device);
        if (prior != null) body.put("sessionId", prior.sid).put("resumeToken", prior.token);
        receiveAndDrain(h, socket, new TextMessage(hello.toString()));
        var ready = parse(socket.sent.getFirst()).path("payload");
        var client = new Client(socket, ready.path("sessionId").asText(), ready.path("resumeToken").asText());
        assertFalse(client.sid.isBlank());
        assertFalse(client.token.isBlank());
        if (prior != null) {
            assertEquals(prior.sid, client.sid);
            assertEquals("resumed", ready.path("sessionState").asText());
        }
        System.out.printf("device=%s state=%s sid=%s epoch=%s%n", device, ready.path("sessionState"),
                client.sid, h.handshake().connection(socket).epoch);
        return client;
    }

    private void drain(VoiceGatewayHandler h, StubSession s) throws Exception {
        var st = h.handshake().connection(s);
        st.connExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        GatewayWriteOrderTest.awaitWrites(st.writer);
    }

    private void text(VoiceGatewayHandler h, Client c, String value, boolean duplicate) throws Exception {
        var socket = c.socket;
        receiveAndDrain(h, socket, new TextMessage(textRequest(c.sid, "same-request", "seg-text", value)));
        if (duplicate) assertEquals("DUPLICATE_REQUEST", awaitType(socket, "error").at("/payload/code").asText());
        else awaitReplyFor(socket, "seg-text");
        drain(h, socket);
        var frames = terminals(socket, "seg-text");
        System.out.println("text " + frames);
        assertEquals(1, frames.size());
        assertEquals(duplicate ? "error" : "reply", frames.getFirst().path("type").asText());
        assertEquals("same-request", frames.getFirst().at("/payload/requestId").asText());
    }

    @Test void independentDevices() throws Exception { exercise(false, true, true); }
    @Test void recoveredSession() throws Exception { exercise(true, true, true); }
    @Test void noInterferenceLegacy() throws Exception { exercise(false, false, false); }
    @Test void recoveredSessionLegacy() throws Exception { exercise(true, true, false); }

    @Test void independentCloseOnly() throws Exception { exercise(false, true, false); }

    private void exercise(boolean resume, boolean interfere, boolean negotiated) throws Exception {
        var streams = new CopyOnWriteArrayList<CaptureLifecycleTest.Input>();
        var sinks = new CopyOnWriteArrayList<OnlineAsrSink>();
        var calls = new CopyOnWriteArrayList<String>();
        var cancelled = new AtomicInteger();
        StreamingAsrProvider asr = (ctx, sink) -> {
            var input = new CaptureLifecycleTest.Input();
            streams.add(input);
            sinks.add(sink);
            return input;
        };
        LlmProvider model = (value, ctx) -> {
            calls.add(value);
            return CompletableFuture.completedFuture(Reply.ofText("answer-" + value));
        };
        var travel = new TravelGuideProvider() {
            public void cancel(SessionContext ctx, String uid) { cancelled.incrementAndGet(); }
        };
        var classic = new ClassicOnlineSpeechProvider(asr, model, travel);
        var backend = System.getenv("TURN07_BACKEND");
        assertTrue(List.of("classic", "omni").contains(backend));
        var options = GatewayOptions.builder().authEnabled(true)
                .authDevices(Map.of("A", "fixture-A", "B", "fixture-B"))
                .turnTerminalEnabled(true).safetyTimeoutMs(10000).build();
        try (var hybrid = backend.equals("omni") ? new HybridBusinessChatSpeechProvider(asr,
                     BusinessSpeechDelegate.bind(classic, classic::completeBusinessText),
                     new ClassicOnlineSpeechProvider(asr, model)) : null;
             var h = new VoiceGatewayHandler(hybrid == null ? classic : hybrid,
                     (value, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                     TurnRecognizer.NONE, new SessionRegistry(), options)) {
            System.out.printf("provider=%s resume=%s interfere=%s negotiated=%s%n",
                    (hybrid == null ? classic : hybrid).getClass(), resume, interfere, negotiated);
            var old = connect(h, "A", null, negotiated);
            text(h, old, "first", false);
            if (interfere) capture(h, old.socket, old.sid, "shared");
            var live = connect(h, resume ? "A" : "B", resume ? old : null, negotiated);
            if (!resume) assertNotEquals(old.sid, live.sid);
            var state = h.handshake().connection(live.socket);
            assertNotEquals(h.handshake().connection(old.socket).epoch, state.epoch);
            capture(h, live.socket, live.sid, "shared");
            assertEquals(interfere ? 2 : 1, streams.size());
            var active = streams.getLast();
            var owner = state.capture;
            assertNotNull(owner);
            if (interfere) {
                var first = streams.getFirst();
                assertEquals(0, first.cancelled.get());
                if (negotiated) {
                    boolean wrong = "1".equals(System.getenv("TURN07_WRONG_TARGET"));
                    receiveAndDrain(h, wrong ? live.socket : old.socket, cancelSegment("seg-shared"));
                    assertEquals(0, active.cancelled.get(), "live stream cancelled");
                    assertTrue(first.released.await(3, TimeUnit.SECONDS));
                    assertSame(owner, state.capture);
                    sinks.getFirst().onResult("stale-before-close", false);
                }
                var oldWriter = h.handshake().connection(old.socket).writer;
                GatewayWriteOrderTest.awaitWrites(oldWriter);
                int before = old.socket.sent.size();
                h.afterConnectionClosed(old.socket, CloseStatus.NORMAL);
                sinks.getFirst().onTurnEstablished();
                sinks.getFirst().onResult("stale-after-close", true);
                GatewayWriteOrderTest.awaitWrites(oldWriter);
                assertEquals(before, old.socket.sent.size());
                assertEquals(1, first.cancelled.get());
                assertEquals(0, first.finished.get());
                System.out.printf("old cancel=%s finish=%s terminals=%s lateASR after close%n",
                        first.cancelled, first.finished, terminals(old.socket, "seg-shared"));
                assertEquals(negotiated ? 1 : 0, terminals(old.socket, "seg-shared").size());
                assertTrue(terminals(old.socket, "seg-shared").stream()
                        .allMatch(f -> "CANCELLED".equals(f.at("/payload/reason").asText())));
            }
            assertSame(owner, state.capture);
            sinks.getLast().onTurnEstablished();
            sinks.getLast().onResult("recognized", true);
            h.handleMessage(live.socket, new TextMessage(audioEnd(live.sid)));
            awaitReplyFor(live.socket, "seg-shared");
            drain(h, live.socket);
            text(h, live, "second", resume);
            var result = terminals(live.socket, "seg-shared");
            var frames = live.socket.sent.stream().filter(TextMessage.class::isInstance)
                    .map(VoiceGatewayHandlerTest::parse).filter(f -> !"ready".equals(f.path("type").asText())).toList();
            System.out.printf("live frames=%s finish=%s cancel=%s calls=%s providerCancel=%s%n",
                    frames, active.finished, active.cancelled, calls, cancelled);
            assertFalse(frames.toString().contains("stale-"));
            var finals = frames.stream().filter(f -> "asr_partial".equals(f.path("type").asText())
                    && f.at("/payload/isFinal").asBoolean()).toList();
            assertEquals(1, finals.size());
            assertEquals("recognized", finals.getFirst().at("/payload/text").asText());
            assertEquals("seg-shared", finals.getFirst().at("/payload/segmentId").asText());
            assertEquals(1, result.size());
            assertEquals("reply", result.getFirst().path("type").asText());
            assertEquals("answer-recognized", result.getFirst().at("/payload/text").asText());
            assertEquals(1, active.finished.get());
            assertEquals(0, active.cancelled.get());
            assertEquals(0, cancelled.get());
            assertEquals(resume ? List.of("first", "recognized") : List.of("first", "recognized", "second"), calls);
        }
    }
}
