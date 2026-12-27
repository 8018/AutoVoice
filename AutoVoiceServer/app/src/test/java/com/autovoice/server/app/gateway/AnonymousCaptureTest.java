package com.autovoice.server.app.gateway;

import com.autovoice.server.gateway.GatewayProbe;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;

import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.gateway.TurnRecognizer;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.web.socket.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.awaitility.Awaitility.await;

class AnonymousCaptureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static VoiceGatewayHandler gateway(OnlineSpeechProvider provider) {
        return new VoiceGatewayHandler(provider, (t,c) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                TurnRecognizer.NONE, new SessionRegistry(), GatewayOptions.builder()
                .safetyTimeoutMs(5000).build());
    }

    private static final class Client {
        final WebSocketSession socket = mock(WebSocketSession.class);
        final List<JsonNode> frames = new CopyOnWriteArrayList<>();
        final VoiceGatewayHandler handler;
        final String sid;

        Client(VoiceGatewayHandler handler, String resume) throws Exception {
            this.handler = handler;
            when(socket.getId()).thenReturn(UUID.randomUUID().toString());
            when(socket.isOpen()).thenReturn(true);
            doAnswer(call -> {
                if (call.getArgument(0) instanceof TextMessage msg) frames.add(JSON.readTree(msg.getPayload()));
                return null;
            }).when(socket).sendMessage(any());
            handler.afterConnectionEstablished(socket);
            send("hello", Map.of("client","lab","protocolVersion","1.2","sessionId",resume,
                    "capabilities",List.of()));
            waitFor("ready");
            sid = frames.getFirst().at("/payload/sessionId").asText();
        }

        void send(String type, Map<String, ?> payload) throws Exception {
            handler.handleMessage(socket, new TextMessage(JSON.writeValueAsString(Map.of("type",type,"payload",payload))));
        }

        void waitFor(String type) {
            await().until(() -> frames.stream().anyMatch(f -> type.equals(f.path("type").asText())));
        }

        void record(String segment, boolean explicit, byte[] pcm) throws Exception {
            var start = new HashMap<String, Object>(Map.of("sessionId", sid, "sampleRate", 16000,
                    "channels", 1, "encoding", "pcm_s16le", "segmentId", segment));
            if (explicit) start.put("utteranceId", segment + "-id");
            send("audio_start", start);
            handler.handleMessage(socket, new BinaryMessage(pcm));
        }

        void text(String id, String text) throws Exception {
            sendText(id, text);
            await().until(() -> replies(id) == 1);
        }

        void sendText(String id, String text) throws Exception {
            send("text_request", Map.of("sessionId", sid, "requestId", id, "utteranceId", id,
                    "segmentId", id, "text", text, "language", "zh-CN", "inputSource", "text",
                    "contextVersion", 1, "context", Map.of()));
        }

        long replies(String id) {
            return frames.stream().filter(f -> "reply".equals(f.path("type").asText())
                    && id.equals(f.at("/payload/segmentId").asText())).count();
        }
    }

    static java.util.stream.Stream<Arguments> cases() {
        return List.of("陪我聊聊天", "查天气").stream().flatMap(old ->
                List.of(false, true).stream().flatMap(fallback ->
                        List.of(false, true).stream().flatMap(explicit ->
                                List.of(false, true).stream().map(tagged ->
                                        Arguments.of(old, fallback, explicit, tagged)))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void displacedAudioCannotChangeNextRoute(String old, boolean fallback, boolean explicit,
                                             boolean tagged) throws Exception {
        var starts = new AtomicInteger();
        var recognitions = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        AsrProvider batch = (pcm, ctx) -> {
            recognitions.incrementAndGet();
            return old;
        };
        AsrProvider asr = !fallback ? batch : new StreamingAsrProvider() {
            public StreamingAsrSession start(SessionContext ctx, OnlineAsrSink sink) {
                starts.incrementAndGet();
                throw new IllegalStateException("forced stream failure");
            }
            public String transcribe(byte[] pcm, SessionContext ctx) {
                return batch.transcribe(pcm, ctx);
            }
        };
        LlmProvider model = (text, ctx) -> {
            calls.add(text);
            return CompletableFuture.completedFuture(Reply.ofText("正常回复"));
        };
        var classic = new ClassicOnlineSpeechProvider(asr, model);
        var prepared = new CopyOnWriteArrayList<String>();
        var travel = new TravelGuideProvider() {
            @Override public Reply prepare(Reply reply, String text, SessionContext ctx, String uid, OnlineAudioSink sink) {
                prepared.add(text);
                return reply;
            }
        };
        var business = new ClassicOnlineSpeechProvider(asr, model, travel);
        try (var hybrid = new HybridBusinessChatSpeechProvider(asr,
                BusinessSpeechDelegate.bind(business, business::completeBusinessText), classic);
             var handler = gateway(hybrid)) {
            var client = new Client(handler, "");
            var state = GatewayProbe.connection(handler, client.socket);
            client.record("old", explicit, new byte[]{1, 2});
            assertEquals(fallback ? 1 : 0, starts.get());
            client.text("new", "新的文本");
            assertEquals(!explicit, state.hasAnonymous());
            int beforeEnd = client.frames.size();
            var end = new HashMap<String, Object>(Map.of("sessionId", client.sid, "durationMs", 640));
            if (tagged) end.put("segmentId", "old");
            client.send("audio_end", end);
            client.send("audio_end", end);
            // Drain late-end work before sending the next text, even on the vulnerable implementation.
            state.executor().submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(0, recognitions.get());
            assertEquals(List.of("新的文本"), prepared);
            var sessions = hybrid.getClass().getDeclaredField("chatSessions");
            sessions.setAccessible(true);
            assertTrue(((Map<?, ?>) sessions.get(hybrid)).isEmpty());
            assertTrue(client.frames.stream().skip(beforeEnd).noneMatch(f ->
                    "old".equals(f.at("/payload/segmentId").asText())));
            assertFalse(state.hasCapture());
            assertFalse(state.hasAnonymous());
            assertTrue(state.travelReadyEmpty());
            var slots = state.snapshot();
            assertFalse(slots.recording());
            assertFalse(slots.processing());
            assertFalse(slots.queued());
            client.text("last", "继续");
            assertEquals(List.of("新的文本", "继续"), calls);
            assertEquals(calls, prepared);
            assertEquals(0, client.replies("old"));
            assertEquals(1, client.replies("new"));
            assertEquals(1, client.replies("last"));
        }
    }

    @org.junit.jupiter.api.Test
    void lateEndCannotCancelOrReplacePendingText() throws Exception {
        var pending = new CompletableFuture<Reply>();
        var entered = new CountDownLatch(1);
        var recognitions = new AtomicInteger();
        AsrProvider asr = (pcm, ctx) -> {
            recognitions.incrementAndGet();
            return "查天气";
        };
        LlmProvider model = (text, ctx) -> {
            entered.countDown();
            return pending;
        };
        var classic = new ClassicOnlineSpeechProvider(asr, model);
        try (var hybrid = new HybridBusinessChatSpeechProvider(asr,
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic);
             var handler = gateway(hybrid)) {
            var client = new Client(handler, "");
            var state = GatewayProbe.connection(handler, client.socket);
            client.record("old", false, new byte[]{1, 2});
            client.sendText("new", "新的文本");
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var slots = state.snapshot();
            assertEquals("new", slots.processingSegmentId());
            assertFalse(slots.recording());
            assertFalse(slots.queued());
            client.send("audio_end", Map.of("sessionId", client.sid, "durationMs", 640, "segmentId", "old"));
            assertEquals(slots, state.snapshot());
            assertTrue(pending.complete(Reply.ofText("正常回复")));
            await().until(() -> client.replies("new") == 1);
            state.executor().submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(0, recognitions.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyFreshPcmSurvivesReplacementOrReconnect(boolean disconnect) throws Exception {
        var recognized = new CopyOnWriteArrayList<byte[]>();
        AsrProvider asr = (pcm, ctx) -> {
            recognized.add(pcm);
            return "查天气";
        };
        LlmProvider model = (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("正常回复"));
        var classic = new ClassicOnlineSpeechProvider(asr, model);
        try (var hybrid = new HybridBusinessChatSpeechProvider(asr,
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic);
             var handler = gateway(hybrid)) {
            var first = new Client(handler, "");
            var state = GatewayProbe.connection(handler, first.socket);
            first.record("old", false, new byte[]{1, 2});
            first.text("new", "新的文本");
            assertTrue(state.hasAnonymous());
            var stale = Map.of("sessionId", first.sid, "durationMs", 640, "segmentId", "old");
            if (disconnect) {
                handler.afterConnectionClosed(first.socket, CloseStatus.NORMAL);
                assertFalse(state.hasAnonymous());
                first.send("audio_end", stale);
            }
            var current = disconnect ? new Client(handler, first.sid) : first;
            assertEquals(first.sid, current.sid);
            current.record("fresh", true, new byte[]{3, 4});
            assertFalse(state.hasAnonymous());
            current.send("audio_end", stale);
            var active = GatewayProbe.connection(handler, current.socket);
            assertEquals("fresh", active.captureSegmentId());
            current.send("audio_end", Map.of("sessionId", current.sid, "durationMs", 640, "segmentId", "fresh"));
            await().until(() -> current.replies("fresh") == 1);
            assertEquals(1, recognized.size());
            assertArrayEquals(new byte[]{3, 4}, recognized.getFirst());
        }
    }
}
