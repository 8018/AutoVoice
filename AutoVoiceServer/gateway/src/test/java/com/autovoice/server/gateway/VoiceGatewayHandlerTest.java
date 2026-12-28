package com.autovoice.server.gateway;

import com.autovoice.server.contracts.asr.AsrException;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.testing.TestClock;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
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
import java.nio.ByteBuffer;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 处理器接线测试：手写 WebSocketSession stub 捕获下行消息，验证
 * 握手回调、二进制帧累积、decision→reply 下发顺序与下行 kind 收敛（Classic 为
 * text/action，S2S 为 audio）。
 * 测试环境用极短仲裁参数（safety 1s），fake providers 同步就绪。
 */
class VoiceGatewayHandlerTest {

    @Test
    void streamingSpeechTravelDocumentReachesClientAfterAdmission() throws Exception {
        AtomicReference<OnlineAudioSink> documentSink = new AtomicReference<>();
        AtomicInteger admitted = new AtomicInteger();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "streaming-travel-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("streaming request must not use batch processing");
            }
            @Override public OnlineSpeechStream openStream(SessionContext ctx, String uid,
                                                            OnlineAudioSink sink,
                                                            com.autovoice.server.contracts.OnlineAsrSink asrSink) {
                documentSink.set(sink);
                return new OnlineSpeechStream() {
                    @Override public void append(byte[] pcm) {}
                    @Override public CompletableFuture<OnlineSpeechResult> finish() {
                        Intent intent = Intent.of("1.0", "travel", "plan_guide", Map.of(
                            "city", SlotValue.stringValue("杭州"), "days", SlotValue.number(2)), 1,
                                "llm.plan_travel", null);
                        return CompletableFuture.completedFuture(new OnlineSpeechResult(
                                Reply.ofAction(intent, "正在生成北京攻略"), "北京一日游攻略"));
                    }
                    @Override public void cancel() {}
                };
            }
            @Override public void admitTravel(SessionContext ctx, String uid) {
                admitted.incrementAndGet();
                documentSink.get().onDocument("start", "");
                documentSink.get().onDocument("delta", "# 北京攻略");
                documentSink.get().onDocument("complete", "");
            }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(),
                registry, options().build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "seg-stream-travel")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            JsonNode marker = awaitReplyFor(s, "seg-stream-travel");
            assertEquals("travel", marker.at("/payload/intent/domain").asText());
            assertNull(findTextFrame(s, "document_stream"));
            h.handleMessage(s, new TextMessage("{\"type\":\"travel_start\",\"payload\":{"
                    + "\"segmentId\":\"seg-stream-travel\",\"utteranceId\":\"u-1\"}}"));
            assertEquals(1, admitted.get());
            List<JsonNode> docs;
            long deadline = System.currentTimeMillis() + 5_000;
            do {
                synchronized (s.sent) {
                    docs = s.sent.stream().filter(TextMessage.class::isInstance)
                            .map(VoiceGatewayHandlerTest::parse)
                            .filter(frame -> "document_stream".equals(frame.path("type").asText())).toList();
                }
                if (docs.size() >= 3) break;
                Thread.sleep(20);
            } while (System.currentTimeMillis() < deadline);
            assertEquals(List.of("start", "delta", "complete"), docs.stream()
                    .map(frame -> frame.at("/payload/operation").asText()).toList());
            assertEquals("# 北京攻略", docs.get(1).at("/payload/text").asText());
        } finally { h.close(); }
    }

    @Test
    void newsNeedsNegotiationAndCurrentTurnStart() throws Exception {
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "news-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                var slot = (com.autovoice.server.businesscatalog.NewsSlot)ctx.attrs().get("news_stream_v1");
                if (slot == null) return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("旧版"),"新闻"));
                slot.prepare(out -> out.accept("**杭州**新闻"), () -> {});
                var intent = Intent.of("1.0","news","read_briefing",Map.of(),1,"llm.news",null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofAction(intent,"正在整理新闻"),"新闻"));
            }
        };
        try (var h = new VoiceGatewayHandler(provider,ttsOk(),noopOffline(),registry,
                GatewayOptions.builder().newsEnabled(true).build())) {
            var s = open(h);
            receiveAndDrain(h, s,new TextMessage("""
                    {"type":"hello","payload":{"client":"autovoice-android","protocolVersion":"1.1",
                    "capabilities":["markdown_reply","news_stream_v1"]}}
                    """));
            var ready = parse(s.sent.get(0)).path("payload");
            assertTrue(ready.path("capabilities").toString().contains("news_stream_v1"));
            String sid = ready.path("sessionId").asText();
            h.handleMessage(s,new TextMessage(audioStart(sid,"seg-news")));
            h.handleMessage(s,new BinaryMessage(new byte[]{1}));
            h.handleMessage(s,new TextMessage(audioEnd(sid)));
            assertEquals("news", awaitReplyFor(s,"seg-news").at("/payload/intent/domain").asText());
            assertNull(findTextFrame(s,"news_stream"));
            h.handleMessage(s,new TextMessage("""
                    {"type":"news_start","payload":{"segmentId":"seg-news","utteranceId":"u-1"}}
                    """));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < end) {
                synchronized (s.sent) {
                    var frames = s.sent.stream().filter(TextMessage.class::isInstance)
                            .map(VoiceGatewayHandlerTest::parse)
                            .filter(m -> "news_stream".equals(m.path("type").asText())).toList();
                    if (frames.size() == 3) {
                        assertEquals("杭州新闻",frames.get(2).at("/payload/speakText").asText());
                        return;
                    }
                }
                Thread.sleep(10);
            }
            org.junit.jupiter.api.Assertions.fail("missing news complete");
        }
    }

    @Test
    void travelMarkerPrecedesMarkdownAndRequiresClientBusinessAdmission() throws Exception {
        AtomicReference<OnlineAudioSink> documentSink = new AtomicReference<>();
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "travel-test"; }
            @Override public void cancel(SessionContext context, String uid) { cancelled.incrementAndGet(); }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                return process(pcm, ctx, uid, OnlineAudioSink.NOOP);
            }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid, OnlineAudioSink sink) {
                com.autovoice.server.businesscatalog.speech.OperationSink.bind(sink, cancelled::incrementAndGet);
                documentSink.set(sink);
                Intent marker = Intent.of("1.0", "travel", "plan_guide", Map.of(
                            "city", SlotValue.stringValue("杭州"), "days", SlotValue.number(2)), 1,
                        "llm.plan_travel", null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAction(marker, "正在生成北京攻略"), "北京一日游攻略"));
            }
            @Override public void admitTravel(SessionContext ctx, String uid) {
                admitted.incrementAndGet();
                documentSink.get().onDocument("start", "");
                documentSink.get().onDocument("delta", "# 北京攻略。");
                documentSink.get().onDocument("delta", "介绍政");
                documentSink.get().onDocument("delta", "治领袖。");
                documentSink.get().onDocument("delta", "迟到的内容。");
                documentSink.get().onDocument("complete", "");
            }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(),
                registry, options().build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "seg-travel")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            JsonNode marker = awaitReplyFor(s, "seg-travel");
            assertEquals("travel", marker.at("/payload/intent/domain").asText());
            assertNull(findTextFrame(s, "document_stream"));
            String uid = "u-1";
            h.handleMessage(s, new TextMessage("{\"type\":\"travel_start\",\"payload\":{"
                    + "\"segmentId\":\"wrong\",\"utteranceId\":\"" + uid + "\"}}"));
            assertEquals(0, admitted.get());
            h.handleMessage(s, new TextMessage("{\"type\":\"travel_start\",\"payload\":{"
                    + "\"segmentId\":\"seg-travel\",\"utteranceId\":\"" + uid + "\"}}"));
            assertEquals(1, admitted.get());
            List<JsonNode> docs;
            long deadline = System.currentTimeMillis() + 5_000;
            do {
                synchronized (s.sent) {
                    docs = s.sent.stream().filter(TextMessage.class::isInstance)
                            .map(VoiceGatewayHandlerTest::parse)
                            .filter(frame -> "document_stream".equals(frame.path("type").asText())).toList();
                }
                if (docs.size() >= 3) break;
                Thread.sleep(20);
            } while (System.currentTimeMillis() < deadline);
            assertEquals(List.of("start", "delta", "error"), docs.stream()
                    .map(frame -> frame.at("/payload/operation").asText()).toList());
            assertEquals("# 北京攻略。", docs.get(1).at("/payload/text").asText());
            assertEquals("北京攻略。", docs.get(1).at("/payload/speakText").asText());
            assertEquals("不支持这个问题，换个别的吧。",docs.get(2).at("/payload/text").asText());
            assertEquals(1,cancelled.get());
        } finally { h.close(); }
    }

    @Test
    void textRequestUsesTextProviderWithoutAudioOrAsrAndRejectsReplay() throws Exception {
        AtomicInteger textCalls = new AtomicInteger();
        AtomicInteger audioCalls = new AtomicInteger();
        class TextOnline implements OnlineSpeechProvider, OnlineTextProvider {
            @Override public String id() { return "text-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                audioCalls.incrementAndGet();
                throw new AssertionError("text must not enter audio pipeline");
            }
            @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                textCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到：" + text), ""));
            }
        }
        VoiceGatewayHandler h = new VoiceGatewayHandler(new TextOnline(), ttsOk(), noopOffline(),
                registry, options().build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            assertEquals("text_recognition_v1", parse(s.sent.get(0)).path("payload")
                    .path("capabilities").get(0).asText());
            String request = textRequest(sid, "req-1", "text-seg-1", "导航到公司");
            h.handleMessage(s, new TextMessage(request));
            JsonNode reply = awaitType(s, "reply");
            assertEquals("req-1", reply.path("payload").path("requestId").asText());
            assertEquals("text-seg-1", reply.path("payload").path("segmentId").asText());
            assertEquals("收到：导航到公司", reply.path("payload").path("text").asText());
            assertFalse(reply.path("payload").has("asrText"));
            h.handleMessage(s, new TextMessage(request));
            assertEquals("DUPLICATE_REQUEST", awaitType(s, "error").path("payload").path("code").asText());
            assertEquals(1, textCalls.get());
            assertEquals(0, audioCalls.get());
            assertNull(findTextFrame(s, "asr_partial"));
            assertNull(findTextFrame(s, "asr_turn_started"));
        } finally {
            h.close();
        }
    }

    @Test void textLocationIsRequestOwnedAndAbsentOrInvalidPayloadClearsIt() throws Exception {
        List<SessionContext> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        class TextOnline implements OnlineSpeechProvider, OnlineTextProvider {
            @Override public String id() { return "location-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("text must not enter audio pipeline");
            }
            @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                observed.add(ctx);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到"), ""));
            }
        }
        VoiceGatewayHandler h = new VoiceGatewayHandler(new TextOnline(), ttsOk(), noopOffline(),
                registry, options().build());
        try {
            StubSession session = open(h);
            String sid = handshake(h, session);
            for (int i = 0; i < 3; i++) {
                var message = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(textRequest(sid, "loc" + i, "seg" + i, "找博物馆"));
                var payload = (com.fasterxml.jackson.databind.node.ObjectNode) message.path("payload");
                if (i != 1) {
                    payload.putObject("locationContext").put("version", 1).put("latitude", i == 2 ? 91 : 39.9)
                            .put("longitude", 116.4).put("coordinateSystem", "WGS84")
                            .put("capturedAtEpochMs", System.currentTimeMillis() - 1000).put("ageMs", 1000)
                            .put("accuracyMeters", 30).put("source", "live");
                }
                session.sent.clear();
                h.handleMessage(session, new TextMessage(message.toString()));
                awaitType(session, "reply");
            }
            assertEquals(3, observed.size());
            assertNotNull(RequestLocation.from(observed.get(0)));
            assertNull(RequestLocation.from(observed.get(1)));
            assertNull(RequestLocation.from(observed.get(2)));
            assertEquals(39.9, RequestLocation.from(observed.get(0)).latitude());
        } finally { h.close(); }
    }

    @Test void textArrivingDuringAudioCaptureCannotReplaceTheAudioSnapshot() throws Exception {
        var observed = new java.util.concurrent.CopyOnWriteArrayList<RequestLocation>();
        var processCalls = new AtomicInteger();
        class BothOnline implements OnlineSpeechProvider, OnlineTextProvider {
            @Override public void observeAnonymousLocation(RequestLocation frozen) {
                observed.add(frozen);
            }
            @Override public String id() { return "location-overlap"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                processCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("语音收到"), "找博物馆"));
            }
            @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                assertNull(RequestLocation.from(ctx));
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("文字收到"), ""));
            }
        }
        var handler = new VoiceGatewayHandler(new BothOnline(), ttsOk(), noopOffline(), registry, options().build());
        try {
            var socket = open(handler);
            String sid = handshake(handler, socket);
            var audio = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(audioStart(sid, "voice-snapshot"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) audio.path("payload")).putObject("locationContext")
                    .put("version", 1).put("latitude", 39.9).put("longitude", 116.4).put("coordinateSystem", "GCJ02")
                    .put("capturedAtEpochMs", System.currentTimeMillis() - 1_000).put("ageMs", 1_000)
                    .put("accuracyMeters", 25).put("source", "live");
            handler.handleMessage(socket, new TextMessage(audio.toString()));
            handler.handleMessage(socket, new BinaryMessage(new byte[]{1, 2}));
            handler.handleMessage(socket, new TextMessage(textRequest(sid, "text-overlap", "text-overlap", "你好")));
            awaitType(socket, "reply");
            socket.sent.clear();
            handler.handleMessage(socket, new TextMessage(audioEnd(sid)));
            handler.handleMessage(socket, new TextMessage(audioEnd(sid)));
            assertEquals(1, observed.size());
            assertEquals(39.9, observed.getFirst().latitude());
            assertEquals(0, processCalls.get());
        } finally { handler.close(); }
    }

    @Test
    void navigationContextCannotFallThroughToLegacyHandlersBeforeNegotiation() throws Exception {
        var handler = new VoiceGatewayHandler(online(Reply.ofText("legacy")), ttsOk(),
                noopOffline(), registry, options().build());
        try {
            var session = open(handler);
            String sid = handshake(handler, session);
            var frame = MAPPER.readTree(TestFixtures.read("gateway-navigation-proposal-audio.json"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) frame.get("payload")).put("sessionId", sid);
            handler.handleMessage(session, new TextMessage(frame.toString()));
            assertEquals("UNSUPPORTED_CAPABILITY", awaitType(session, "error").path("payload").path("code").asText());
            assertNull(findTextFrame(session, "reply"));
        } finally {
            handler.close();
        }
    }

    @Test
    void unsupportedTextRequestIsExplicitlyRejectedAndNotAdvertised() throws Exception {
        VoiceGatewayHandler h = new VoiceGatewayHandler(online(Reply.ofText("audio only")), ttsOk(),
                noopOffline(), registry, options().build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            assertFalse(parse(s.sent.get(0)).path("payload").has("capabilities"));
            h.handleMessage(s, new TextMessage(textRequest(sid, "req-2", "text-seg-2", "你好")));
            assertEquals("UNSUPPORTED_CAPABILITY", awaitType(s, "error").path("payload").path("code").asText());
            assertNull(findTextFrame(s, "reply"));
        } finally {
            h.close();
        }
    }

    @Test
    void cancelledTextRequestCannotDeliverLateReply() throws Exception {
        CompletableFuture<OnlineSpeechResult> held = new CompletableFuture<>();
        CountDownLatch invoked = new CountDownLatch(1);
        class TextOnline implements OnlineSpeechProvider, OnlineTextProvider {
            @Override public String id() { return "text-held"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("audio path should not be called");
            }
            @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                invoked.countDown();
                if ("req-after".equals(uid)) {
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("after"), ""));
                }
                return held;
            }
        }
        VoiceGatewayHandler h = new VoiceGatewayHandler(new TextOnline(), ttsOk(), noopOffline(),
                registry, options().build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(textRequest(sid, "req-cancel", "text-cancel", "你好")));
            assertTrue(invoked.await(5, TimeUnit.SECONDS));
            h.handleMessage(s, new TextMessage(
                    "{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"text-cancel\"}}"));
            // A different accepted request proves the connection worker progressed past the cancelled result.
            h.handleMessage(s, new TextMessage(textRequest(sid, "req-after", "text-after", "再见")));
            assertEquals("after", awaitReplyFor(s, "text-after").path("payload").path("text").asText());
            held.complete(new OnlineSpeechResult(Reply.ofText("late"), ""));
            synchronized (s.sent) {
                assertFalse(s.sent.stream().filter(TextMessage.class::isInstance)
                        .map(VoiceGatewayHandlerTest::parse)
                        .anyMatch(frame -> "reply".equals(frame.path("type").asText())
                                && "text-cancel".equals(frame.path("payload").path("segmentId").asText())));
            }
        } finally {
            held.complete(new OnlineSpeechResult(Reply.ofText("late"), ""));
            h.close();
        }
    }

    static String textRequest(String sessionId, String requestId, String segmentId, String text) {
        return "{\"type\":\"text_request\",\"payload\":{\"sessionId\":\"" + sessionId
                + "\",\"requestId\":\"" + requestId + "\",\"utteranceId\":\"" + requestId
                + "\",\"segmentId\":\"" + segmentId + "\",\"text\":\"" + text
                + "\",\"language\":\"zh-CN\",\"inputSource\":\"text\",\"contextVersion\":1,\"context\":{}}}";
    }

    @Test
    void shutdownCancelsEveryOpenRecognitionStreamEvenWhenOneCancelFails() {
        AtomicInteger cancelled = new AtomicInteger();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "shutdown-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("No completed utterance expected");
            }
            @Override public com.autovoice.server.businesscatalog.speech.OnlineSpeechStream openStream(
                    SessionContext ctx, String uid, OnlineAudioSink audio,
                    com.autovoice.server.contracts.OnlineAsrSink asr) {
                return new com.autovoice.server.businesscatalog.speech.OnlineSpeechStream() {
                    @Override public void append(byte[] pcm) { }
                    @Override public CompletableFuture<OnlineSpeechResult> finish() {
                        return new CompletableFuture<>();
                    }
                    @Override public void cancel() {
                        cancelled.incrementAndGet();
                        throw new IllegalStateException("upstream already disconnected");
                    }
                };
            }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(),
                registry, options().build());
        for (int i = 0; i < 2; i++) {
            StubSession s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid)));
        }
        h.close();
        assertEquals(2, cancelled.get());
        h.close();
        assertEquals(2, cancelled.get(), "Repeated shutdown must not cancel detached streams again");
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] WAV = {0x52, 0x49, 0x46, 0x46};
    private static final long SAFETY = 1000;
    private static final long ASR_FAIL_WAIT = 100;

    private final SessionRegistry registry = new SessionRegistry();

    /** 测试默认选项：与旧 7 参构造一致（safety/ASR 兜底窗口），新闻默认关闭。 */
    private static GatewayOptions.Builder options() {
        return GatewayOptions.builder().safetyTimeoutMs(SAFETY).asrFailWaitMs(ASR_FAIL_WAIT)
                .newsEnabled(false);
    }

    private static TurnRecognizer noopOffline() {
        return TurnRecognizer.NONE;
    }

    private static TurnRecognizer hitOffline(String text) {
        return (turnId, input, context) -> java.util.concurrent.CompletableFuture.completedFuture(
                java.util.Optional.of(new com.autovoice.server.contracts.NluHit(input,
                    com.autovoice.server.contracts.Intent.of("1.0", "climate", "power_on", java.util.Map.of(), 1.0, "rexuninlu", null))));
    }

    // ---------- 接线：hello → ready ----------

    @Test
    void helloGetsReadyWithAdoptedSession() {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(hello()));

        assertEquals(1, s.sent.size());
        JsonNode ready = parse(s.sent.get(0));
        assertEquals("ready", ready.get("type").asText());
        JsonNode p = ready.get("payload");
        assertTrue(p.has("sessionId"));
        assertEquals("zh-CN", p.get("language").asText());
        assertEquals("1.1", p.get("protocolVersion").asText());
        // 时钟同步：ready 携带服务器墙钟毫秒（客户端估算偏移用）；±5s 容忍避免 flaky
        assertTrue(p.has("serverTime"), "ready 应携带 serverTime");
        long serverTime = p.get("serverTime").asLong();
        assertTrue(Math.abs(serverTime - System.currentTimeMillis()) < 5_000L,
                "serverTime 应近似当前时间，实际偏差 %d ms".formatted(System.currentTimeMillis() - serverTime));
        // 会话已登记（demo-1 不存在 → 新建）
        assertNotNull(registry.get(p.get("sessionId").asText()));
    }

    // ---------- 接线：完整段 → decision 先行 + reply(action，无音频) ----------

    private static final String CHAT_CAP = "realtime_chat_v1";

    private static Intent chatIntent(String name) {
        return Intent.of("1.0", "conversation", name, Map.of(), 1, "chat", null);
    }

    private static final class ChatFixture implements AutoCloseable {
        final List<RealtimeChatSink> sinks = new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger closed = new AtomicInteger();
        final CountDownLatch firstClose = new CountDownLatch(1);
        final AtomicInteger frames = new AtomicInteger();
        final VoiceGatewayHandler handler;
        final StubSession socket;
        final String sid;
        int sequence;

        ChatFixture(boolean offer, Runnable opening) throws Exception {
            handler = new VoiceGatewayHandler(online(Reply.ofAction(chatIntent("enter_chat"), "连接中")),
                    ttsOk(), noopOffline(), new SessionRegistry(), options().realtimeChatProvider((ctx, sink) -> {
                        sinks.add(sink);
                        opening.run();
                        return new RealtimeChatSession() {
                            public void appendAudio(byte[] pcm) { frames.incrementAndGet(); }
                            public void close() { closed.incrementAndGet(); firstClose.countDown(); }
                        };
                    }).build());
            socket = open(handler);
            send("hello", Map.of("client","autovoice-android","protocolVersion","1.1",
                    "capabilities",offer ? List.of(CHAT_CAP) : List.of()));
            var ready = await("ready");
            sid = ready.path("sessionId").asText();
            assertEquals(offer, ready.path("capabilities").toString().contains(CHAT_CAP));
        }

        void send(String type, Map<String, Object> payload) {
            handler.handleMessage(socket, new TextMessage(GatewayCodec.encode(type, payload)));
        }

        void command(String type, String id) {
            send(type, Map.of("sessionId", sid, "chatId", id));
        }

        void pcm() { handler.handleMessage(socket, new BinaryMessage(new byte[]{1, 2})); }

        JsonNode await(String type) throws Exception {
            var payload = awaitType(socket, type).path("payload");
            // StubSession records the frame before the writer commits the ready state.
            if ("chat_ready".equals(type)) GatewayWriteOrderTest.awaitWrites(handler.handshake().connection(socket).writer);
            socket.sent.clear();
            return payload;
        }

        JsonNode enter() throws Exception {
            String segment = "s-" + ++sequence;
            handler.handleMessage(socket, new TextMessage(audioStartWithUtteranceId(sid, segment, segment)));
            pcm();
            handler.handleMessage(socket, new TextMessage(audioEnd(sid)));
            return await("reply");
        }

        public void close() { handler.close(); }
    }

    @Test void realtimeBridgeChecksAlternateProviderBeforeReleasingPcm() throws Exception {
        try (var f = new ChatFixture(true, () -> {})) {
            f.enter();
            f.command("chat_start", java.util.UUID.randomUUID().toString());
            f.await("chat_ready");
            var sink = f.sinks.getFirst();
            for (boolean withAction : List.of(true, false)) {
                sink.onStart(24000, 1, "pcm_s16le");
                sink.onReplyText("好的", false);
                sink.onChunk(new byte[]{1, 2});
                sink.onComplete(withAction ? "好的" : "我帮您打开了车窗",
                        withAction ? SegmentPipelineTest.windowIntent() : null, "开窗");
                var end = awaitType(f.socket, "audio_reply_end").path("payload");
                assertEquals("请再说一次需要的车辆操作", end.path("speakText").asText());
                assertFalse(end.has("intent"));
                assertNull(findTextFrame(f.socket, "reply_partial"));
                assertFalse(f.socket.sent.stream().anyMatch(m -> m instanceof BinaryMessage));
                f.socket.sent.clear();
            }
            sink.onStart(24000, 1, "pcm_s16le");
            sink.onChunk(new byte[]{3, 4});
            sink.onComplete("晴天", null, "");
            assertEquals("晴天", awaitType(f.socket, "audio_reply_end").at("/payload/speakText").asText());
            assertTrue(f.socket.sent.stream().anyMatch(m -> m instanceof BinaryMessage));
        }
    }

    @Test void standaloneChatRequiresDeliveredVoiceTurnAndNegotiation() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        try (var f = new ChatFixture(false, () -> {})) {
            var reply = f.enter();
            assertFalse(reply.has("intent"));
            assertTrue(reply.path("text").asText().contains("升级"));
            f.command("chat_start", id);
            assertEquals("CHAT_UNSUPPORTED", f.await("error").path("code").asText());
        }
        try (var f = new ChatFixture(true, () -> {})) {
            f.command("chat_start", id);
            assertEquals(id, f.await("error").path("chatId").asText());
            f.enter();
            f.send("cancel_turn", Map.of("segmentId", "s-1"));
            f.command("chat_start", id);
            f.await("error");
            f.enter();
            f.handler.handleMessage(f.socket, new TextMessage(audioStart(f.sid, "next")));
            f.command("chat_start", id);
            f.await("error");
            assertTrue(f.sinks.isEmpty());
        }
    }

    @Test void standaloneChatDefersImmediateStartUntilWriteReceipt() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        try (var f = new ChatFixture(true, () -> {})) {
            var duringWrite = new AtomicInteger(-1);
            f.socket.beforeReply = () -> {
                f.command("chat_start", id);
                duringWrite.set(f.sinks.size());
            };
            f.handler.handleMessage(f.socket, new TextMessage(audioStart(f.sid, "entry")));
            f.pcm();
            f.handler.handleMessage(f.socket, new TextMessage(audioEnd(f.sid)));
            assertEquals(id, f.await("chat_ready").path("chatId").asText());
            assertEquals(0, duringWrite.get());
            assertEquals(1, f.sinks.size());
        }
    }

    @Test void standaloneChatCancelsOpeningAndClosesEvenLateSessions() throws Exception {
        var opening = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var f = new ChatFixture(true, () -> {
            opening.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException expected) { interrupted.countDown(); }
        })) {
            String id = java.util.UUID.randomUUID().toString();
            f.enter();
            f.command("chat_start", id);
            assertTrue(opening.await(2, TimeUnit.SECONDS));
            f.pcm();
            f.handler.handleMessage(f.socket, new TextMessage(textRequest(f.sid, "req", "text", "测试")));
            assertEquals("BUSY", f.await("error").path("code").asText());
            f.command("chat_start", java.util.UUID.randomUUID().toString());
            f.await("error");
            assertEquals(0, f.frames.get());
            f.command("chat_finish", id);
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            assertTrue(f.firstClose.await(2, TimeUnit.SECONDS));
            assertNull(findTextFrame(f.socket, "chat_ready"));
            assertEquals("action", f.enter().path("kind").asText());
        } finally { release.countDown(); }
    }

    @Test void standaloneChatFailureIsRedactedAndRetiresGrant() throws Exception {
        try (var f = new ChatFixture(true, () -> { throw new IllegalStateException("private"); })) {
            String id = java.util.UUID.randomUUID().toString();
            f.enter();
            f.command("chat_start", id);
            var error = f.await("error");
            assertEquals("CHAT_CONNECT_FAILED", error.path("code").asText());
            assertFalse(error.toString().contains("private"));
            f.command("chat_start", java.util.UUID.randomUUID().toString());
            f.await("error");
            assertEquals(1, f.sinks.size());
            assertEquals("action", f.enter().path("kind").asText());
        }
    }

    @Test void standaloneChatHoldsInputDuringReadyWriteUntilReceipt() throws Exception {
        for (String result : List.of("success", "failure", "finish")) {
            try (var f = new ChatFixture(true, () -> {})) {
                String id = java.util.UUID.randomUUID().toString();
                f.enter();
                var observed = new AtomicInteger(-1);
                var during = new CountDownLatch(1);
                f.socket.duringReady = () -> {
                    f.pcm();
                    f.pcm();
                    observed.set(f.frames.get());
                    if ("finish".equals(result)) f.command("chat_finish", id);
                    if ("failure".equals(result)) f.socket.failWrite = true;
                    during.countDown();
                };
                var writer = f.handler.handshake().connection(f.socket).writer;
                f.command("chat_start", id);
                assertTrue(during.await(5, TimeUnit.SECONDS));
                GatewayWriteOrderTest.awaitWrites(writer);
                assertEquals(0, observed.get());
                assertEquals("success".equals(result) ? 2 : 0, f.frames.get(), result);
            }
        }
    }

    @Test void standaloneChatIsolatesGenerationsAndReturnsToOrdinarySpeech() throws Exception {
        try (var f = new ChatFixture(true, () -> {})) {
            String old = null;
            for (int i = 0; i < 100; i++) {
                assertEquals("enter_chat", f.enter().path("intent").path("intent").asText());
                String id = java.util.UUID.randomUUID().toString();
                if (i == 0) {
                    f.send("chat_start", Map.of("sessionId", f.sid));
                    assertFalse(f.await("error").has("chatId"));
                    f.send("chat_start", Map.of("sessionId", "wrong", "chatId", id));
                    assertEquals(id, f.await("error").path("chatId").asText());
                }
                f.command("chat_start", id);
                f.command("chat_start", id);
                assertEquals(id, f.await("chat_ready").path("chatId").asText());
                if (old != null) {
                    f.command("chat_finish", old);
                    var retired = f.sinks.get(i-1);
                    retired.onChunk(new byte[]{1,2});
                    retired.onComplete("", chatIntent("exit_chat"), "");
                    retired.onError(new RuntimeException());
                    retired.onSessionClosed(null);
                }
                f.pcm();
                assertEquals(i+1, f.frames.get());
                if (i == 0) {
                    f.handler.handleMessage(f.socket, new TextMessage(audioStart(f.sid, "busy")));
                    assertEquals("BUSY", f.await("error").path("code").asText());
                    f.pcm();
                    assertEquals(1, f.frames.get());
                    f.handler.handleMessage(f.socket, new TextMessage(audioEnd(f.sid)));
                    f.sinks.getFirst().onComplete("", chatIntent("exit_chat"), "");
                    assertEquals(id, f.await("audio_reply_end").path("chatId").asText());
                    assertTrue(f.firstClose.await(5, TimeUnit.SECONDS));
                } else f.command("chat_finish", id);
                assertEquals(i+1, f.closed.get());
                assertEquals(i+1, f.sinks.size());
                old = id;
            }
            f.command("chat_start", java.util.UUID.randomUUID().toString());
            f.await("error");
        }
    }

    @Test
    void realtimeChatBinaryBypassesSegmentPipelineAndStreamsUnsolicitedReply() throws Exception {
        AtomicInteger ordinaryCalls = new AtomicInteger();
        AtomicReference<byte[]> received = new AtomicReference<>();
        class RealtimeOnline implements OnlineSpeechProvider, RealtimeChatProvider {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                ordinaryCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("wrong"), ""));
            }
            @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
                return new RealtimeChatSession() {
                    @Override public void appendAudio(byte[] pcm) {
                        received.set(pcm);
                        sink.onStart(24_000, 1, "pcm_s16le");
                        sink.onChunk(new byte[]{7, 8});
                        sink.onReplyText("白宫里谁在当家", true);
                        sink.onComplete("白宫里谁在当家", null, "");
                    }
                    @Override public void close() { }
                };
            }
            @Override public String id() { return "realtime-test"; }
        }
        VoiceGatewayHandler h = new VoiceGatewayHandler(new RealtimeOnline(), ttsOk(), noopOffline(),
                registry, options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);
        h.handleMessage(s, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));
        awaitType(s, "chat_ready");
        h.handleMessage(s, new BinaryMessage(new byte[]{1, 2, 3}));
        awaitType(s, "audio_reply_end");

        assertArrayEquals(new byte[]{1, 2, 3}, received.get());
        assertEquals(0, ordinaryCalls.get(), "连续闲聊不得进入普通 ASR/离线/仲裁 SegmentPipeline");
        assertEquals("白宫里谁在当家", findTextFrame(s, "reply_partial").path("payload").path("text").asText());
        assertEquals("白宫里谁在当家", findTextFrame(s, "audio_reply_end").path("payload").path("speakText").asText());
        JsonNode start = findTextFrame(s, "audio_reply_start");
        assertTrue(start.get("payload").get("chat").asBoolean());
        assertTrue(s.sent.stream().anyMatch(message -> message instanceof BinaryMessage));
        h.close();
    }

    @Test
    void chatFinishClosesActiveRealtimeSessionWithoutSpuriousError() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        class RealtimeOnline implements OnlineSpeechProvider, RealtimeChatProvider {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
                return new RealtimeChatSession() {
                    @Override public void appendAudio(byte[] pcm) { }
                    @Override public void close() { closed.set(true); }
                };
            }
            @Override public String id() { return "realtime-close-test"; }
        }
        VoiceGatewayHandler handler = new VoiceGatewayHandler(
                new RealtimeOnline(), ttsOk(), noopOffline(), registry, options().build());
        StubSession socket = open(handler);
        String sid = handshake(handler, socket);
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));
        awaitType(socket, "chat_ready");
        socket.sent.clear();

        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_finish\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));

        assertTrue(closed.get());
        assertFalse(socket.sent.stream().map(VoiceGatewayHandlerTest::parse)
                .anyMatch(message -> "error".equals(message.path("type").asText())));
        handler.close();
    }

    @Test
    void oldRealtimeCallbacksAndFinishCannotAffectNewChat() throws Exception {
        List<RealtimeChatSink> sinks = Collections.synchronizedList(new ArrayList<>());
        class RealtimeOnline implements OnlineSpeechProvider, RealtimeChatProvider {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
                sinks.add(sink);
                return new RealtimeChatSession() {
                    @Override public void appendAudio(byte[] pcm) { }
                    @Override public void close() { }
                };
            }
            @Override public String id() { return "realtime-generation-test"; }
        }
        VoiceGatewayHandler handler = new VoiceGatewayHandler(
                new RealtimeOnline(), ttsOk(), noopOffline(), registry, options().build());
        StubSession socket = open(handler);
        String sid = handshake(handler, socket);
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\",\"chatId\":\"chat-a\"}}"));
        assertEquals("chat-a", awaitType(socket, "chat_ready").path("payload").path("chatId").asText());
        RealtimeChatSink old = sinks.get(0);
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_finish\",\"payload\":{\"sessionId\":\"" + sid + "\",\"chatId\":\"chat-a\"}}"));
        socket.sent.clear();
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\",\"chatId\":\"chat-b\"}}"));
        assertEquals("chat-b", awaitType(socket, "chat_ready").path("payload").path("chatId").asText());
        RealtimeChatSink current = sinks.get(1);
        socket.sent.clear();

        old.onUserSpeechStarted();
        old.onUserTranscript("旧会话", true);
        old.onStart(24_000, 1, "pcm_s16le");
        old.onChunk(new byte[]{1});
        old.onReplyText("旧回复", true);
        old.onComplete("旧回复", null, "");
        old.onSessionClosed(null);
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_finish\",\"payload\":{\"sessionId\":\"" + sid + "\",\"chatId\":\"chat-a\"}}"));
        assertTrue(socket.sent.isEmpty(), "旧会话不得下发帧，也不得关闭新会话");

        current.onStart(24_000, 1, "pcm_s16le");
        current.onComplete("新回复", null, "");
        assertEquals("chat-b", awaitType(socket, "audio_reply_start").path("payload").path("chatId").asText());
        assertEquals("chat-b", awaitType(socket, "audio_reply_end").path("payload").path("chatId").asText());
        handler.close();
    }

    @Test
    void chatFinishWhileOpeningClosesLateSessionWithoutSendingReady() throws Exception {
        CountDownLatch opening = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        class SlowRealtimeOnline implements OnlineSpeechProvider, RealtimeChatProvider {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
                opening.countDown();
                try {
                    assertTrue(release.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return new RealtimeChatSession() {
                    @Override public void appendAudio(byte[] pcm) { }
                    @Override public void close() { closed.countDown(); }
                };
            }
            @Override public String id() { return "realtime-opening-test"; }
        }
        VoiceGatewayHandler handler = new VoiceGatewayHandler(
                new SlowRealtimeOnline(), ttsOk(), noopOffline(), registry, options().build());
        StubSession socket = open(handler);
        String sid = handshake(handler, socket);
        socket.sent.clear();
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));
        assertTrue(opening.await(1, TimeUnit.SECONDS));

        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_finish\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));
        release.countDown();

        assertTrue(closed.await(1, TimeUnit.SECONDS));
        assertFalse(socket.sent.stream().map(VoiceGatewayHandlerTest::parse)
                .anyMatch(message -> "chat_ready".equals(message.path("type").asText())));
        handler.close();
    }

    @Test
    void realtimeSessionClosedDuringOpenReportsMatchingChatFailure() throws Exception {
        class ClosingRealtimeOnline implements OnlineSpeechProvider, RealtimeChatProvider {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public RealtimeChatSession openRealtimeChat(SessionContext ctx, RealtimeChatSink sink) {
                sink.onSessionClosed(new IllegalStateException("upstream closed while opening"));
                return new RealtimeChatSession() {
                    @Override public void appendAudio(byte[] pcm) { }
                    @Override public void close() { }
                };
            }
            @Override public String id() { return "realtime-early-close-test"; }
        }
        VoiceGatewayHandler handler = new VoiceGatewayHandler(
                new ClosingRealtimeOnline(), ttsOk(), noopOffline(), registry, options().build());
        StubSession socket = open(handler);
        String sid = handshake(handler, socket);
        socket.sent.clear();
        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\",\"chatId\":\"chat-opening\"}}"));

        JsonNode error = awaitType(socket, "error").path("payload");
        assertEquals("CHAT_STREAM_FAILED", error.path("code").asText());
        assertEquals("chat-opening", error.path("chatId").asText());
        assertNull(findTextFrame(socket, "chat_ready"));
        handler.close();
    }

    @Test
    void chatStartReportsUnsupportedProvider() throws Exception {
        VoiceGatewayHandler handler = newHandler(asr("x"), llm("unused"), ttsOk());
        StubSession socket = open(handler);
        String sid = handshake(handler, socket);
        socket.sent.clear();

        handler.handleMessage(socket, new TextMessage(
                "{\"type\":\"chat_start\",\"payload\":{\"sessionId\":\"" + sid + "\"}}"));

        JsonNode error = awaitType(socket, "error");
        assertEquals("CHAT_UNSUPPORTED", error.path("payload").path("code").asText());
        handler.close();
    }

    @Test
    void fullSegmentAccumulatesPcmAndEmitsDecisionBeforeActionReply() throws InterruptedException {
        byte[][] asrReceived = new byte[1][];
        VoiceGatewayHandler h = newHandler((pcm, ctx) -> {
            asrReceived[0] = pcm;
            assertFalse(ctx.attrs().containsKey("navigationSelectionId"));
            return "把空调调到二十四度";
        }, llmAction(), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(hello()));
        String sid = parse(s.sent.get(0)).get("payload").get("sessionId").asText();

        // audio_start 携带客户端生成的 segmentId（每轮话语唯一，reply/error 原样回显）
        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
        h.handleMessage(s, new BinaryMessage(new byte[]{3, 4}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));

        awaitSent(s, 5); // ready + ASR 话语成立 + 独立文本 + decision + reply

        assertEquals("asr_turn_started", parse(s.sent.get(1)).get("type").asText());
        JsonNode asrPartial = parse(s.sent.get(2));
        assertEquals("asr_partial", asrPartial.get("type").asText());
        assertEquals("把空调调到二十四度", asrPartial.get("payload").get("text").asText());
        // ASR 不等仲裁；语义链内仍保持 decision 先于 reply。
        JsonNode decision = parse(s.sent.get(3));
        assertEquals("decision", decision.get("type").asText());
        assertEquals("llm_reply", decision.get("payload").get("reason").asText());
        assertEquals("cloud", decision.get("payload").get("arbiter").asText());
        assertEquals("u-1", decision.get("payload").get("utteranceId").asText(),
                "旧客户端（无 utteranceId）回退自增 u-N，行为与改造前一致");

        // TTS 解耦：reply 只携带语义（action + speakText），无 mime/dataBase64
        JsonNode reply = parse(s.sent.get(4));
        assertEquals("reply", reply.get("type").asText());
        JsonNode p = reply.get("payload");
        assertEquals("action", p.get("kind").asText());
        assertFalse(p.has("mime"), "TTS 解耦后 reply 不得携带音频");
        assertFalse(p.has("dataBase64"), "TTS 解耦后 reply 不得携带音频");
        assertEquals("已为您执行空调指令", p.get("speakText").asText());
        assertEquals("set_temperature", p.get("intent").get("intent").asText());
        assertEquals("把空调调到二十四度", p.get("asrText").asText(), "reply 应携带 ASR 识别文本");
        assertEquals("seg-1", p.get("segmentId").asText(), "reply 应回显 audio_start 的 segmentId");

        // 二进制帧已按序累积为完整 PCM 交给 ASR
        assertArrayEquals(new byte[]{1, 2, 3, 4}, asrReceived[0]);
    }

    @Test
    void audioStartClientUtteranceIdFlowsToDecision() throws InterruptedException {
        // 端侧 utteranceId 贯通：audio_start 携带 utteranceId → 决策事件原样采纳（不回落自增 u-N）
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "utt-custom-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 3);

        JsonNode decision = parse(s.sent.get(1));
        assertEquals("decision", decision.get("type").asText());
        assertEquals("utt-custom-1", decision.get("payload").get("utteranceId").asText(),
                "决策事件应携带端侧 utteranceId");
    }

    @Test
    void reconnectRejectsCompletedTurnWithoutReplayingOrRunningPipelineTwice() throws InterruptedException {
        AtomicInteger asrCalls = new AtomicInteger();
        VoiceGatewayHandler h = newHandler((pcm, ctx) -> {
            asrCalls.incrementAndGet();
            return "导航到公司";
        }, llm("已规划路线"), ttsOk());

        StubSession first = open(h);
        String sid = handshake(h, first);
        h.handleMessage(first, new TextMessage(audioStartWithUtteranceId(sid, "seg-retry", "utt-retry")));
        h.handleMessage(first, new BinaryMessage(new byte[]{1}));
        h.handleMessage(first, new TextMessage(audioEnd(sid)));
        awaitSent(first, 5);

        StubSession second = open(h);
        receiveAndDrain(h, second, new TextMessage(helloWithSessionId(sid)));
        assertEquals(sid, parse(second.sent.get(0)).get("payload").get("sessionId").asText());
        h.handleMessage(second, new TextMessage(audioStartWithUtteranceId(sid, "seg-retry", "utt-retry")));
        h.handleMessage(second, new BinaryMessage(new byte[]{1}));
        h.handleMessage(second, new TextMessage(audioEnd(sid)));
        awaitSent(second, 2); // ready + duplicate error（不再重复 ASR/LLM/仲裁）

        assertEquals(1, asrCalls.get());
        JsonNode rejected = parse(second.sent.get(1));
        assertEquals("error", rejected.get("type").asText());
        assertEquals("DUPLICATE_TURN", rejected.get("payload").get("code").asText());
        assertEquals("seg-retry", rejected.get("payload").get("segmentId").asText());
    }

    @Test
    void textReplyCarriesTextAndSpeakTextOmitsIntent() throws InterruptedException {
        // LLM 文本回复（闲聊）：kind=text 且 text 与 speakText 同带（端侧 parseReply 强读 text）
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM回答"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid)));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 3);

        JsonNode reply = parse(s.sent.get(2));
        assertEquals("reply", reply.get("type").asText());
        JsonNode p = reply.get("payload");
        assertEquals("text", p.get("kind").asText());
        assertEquals("LLM回答", p.get("text").asText(), "kind=text 必须携带 text 字段");
        assertEquals("LLM回答", p.get("speakText").asText());
        assertFalse(p.has("intent"), "intent 为 null 时省略字段，不发送 null");
        assertFalse(p.has("segmentId"), "audio_start 未携带 segmentId 时 reply 不得发送该字段");
    }

    // ---------- 离线命令命中 ----------

    @Test
    void offlineHitEmitsOfflineWonActionReply() throws InterruptedException {
        // 离线识别命中（"打开空调"）→ nlu_won：decision 先行，reply=action（intent + speakText）
        VoiceGatewayHandler h = newHandler(asr("打开空调"), llm("LLM"), ttsOk(), hitOffline("打开空调"));
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid)));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 3);
        JsonNode decision = parse(s.sent.get(1));
        assertEquals("nlu_won", decision.get("payload").get("reason").asText());
        assertEquals("nlu-traditional", decision.get("payload").get("route").asText());

        JsonNode reply = parse(s.sent.get(2));
        JsonNode p = reply.get("payload");
        assertEquals("action", p.get("kind").asText());
        assertEquals("climate", p.get("intent").get("domain").asText());
        assertEquals("power_on", p.get("intent").get("intent").asText());
        assertEquals("好的，空调已打开", p.get("speakText").asText());
        assertEquals("打开空调", p.get("asrText").asText(), "NLU 保留共享 ASR 原文");
    }

    @Test
    void s2sAudioReplyKeepsAudioTextAndIntentAfterCloudArbitration() throws InterruptedException {
        Intent intent = Intent.of("1.0", "climate", "power_on", Map.of(), 1.0,
                "qwen-omni.car_control", null);
        OnlineSpeechProvider s2s = online(Reply.ofAudio("audio/wav", WAV, "好的，空调已打开", intent));
        VoiceGatewayHandler h = new VoiceGatewayHandler(s2s, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "s2s-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 3);

        JsonNode payload = parse(s.sent.get(2)).get("payload");
        assertEquals("audio", payload.get("kind").asText());
        assertEquals("audio/wav", payload.get("mime").asText());
        assertArrayEquals(WAV, java.util.Base64.getDecoder().decode(payload.get("dataBase64").asText()));
        assertEquals("好的，空调已打开", payload.get("speakText").asText());
        assertEquals("power_on", payload.get("intent").get("intent").asText());
        assertEquals("s2s-1", payload.get("segmentId").asText());
    }

    @Test
    void s2sStreamsOnlyAfterCloudOfflineMiss() throws InterruptedException {
        byte[] chunk = {10, 11, 12, 13};
        OnlineSpeechProvider streaming = new OnlineSpeechProvider() {
            @Override
            public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm16k, com.autovoice.server.contracts.SessionContext context,
                    String utteranceId) {
                throw new AssertionError("streaming overload expected");
            }

            @Override
            public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm16k, com.autovoice.server.contracts.SessionContext context,
                    String utteranceId, OnlineAudioSink sink) {
                sink.onStart(24_000, 1, "pcm_s16le");
                sink.onChunk(chunk);
                sink.onComplete("Streaming reply", null, "What did I say?");
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAudio("audio/wav", WAV, "流式回答", null), ""));
            }

            @Override public String id() { return "stream-test"; }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(streaming, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);
        h.handleMessage(s, new TextMessage(audioStart(sid, "stream-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 5);

        assertEquals("audio_reply_start", parse(s.sent.get(1)).get("type").asText());
        assertTrue(s.sent.get(2) instanceof BinaryMessage);
        ByteBuffer streamed = ((BinaryMessage) s.sent.get(2)).getPayload();
        byte[] actual = new byte[streamed.remaining()];
        streamed.get(actual);
        assertArrayEquals(chunk, actual);
        JsonNode audioEnd = parse(s.sent.get(3));
        assertEquals("audio_reply_end", audioEnd.get("type").asText());
        assertEquals("What did I say?", audioEnd.get("payload").get("asrText").asText());
        assertEquals("decision", parse(s.sent.get(4)).get("type").asText());
        assertEquals(5, s.sent.size(), "流式轮不得再发送完整 reply");
    }

    @Test
    void cancelTurnUsesProcessingSnapshotAfterNextAudioStart() throws InterruptedException {
        // 新 audio_start 覆盖可变字段后 cancel_turn 仍命中 processing 轮快照：
        // 旧段被拦截零帧、挂起的 provider future 不被取消（拦截而非取消）
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<String> processingUtterance = new AtomicReference<>();
        AtomicBoolean futureCancelled = new AtomicBoolean();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt) {
                futureCancelled.set(true);
                return super.cancel(interrupt);
            }
        };
        OnlineSpeechProvider cancellable = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, com.autovoice.server.contracts.SessionContext ctx, String uid) {
                throw new AssertionError("stream overload expected");
            }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, com.autovoice.server.contracts.SessionContext ctx, String uid,
                    OnlineAudioSink audio) {
                processingUtterance.set(uid);
                started.countDown();
                return pending;
            }
            @Override public String id() { return "cancel-test"; }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(cancellable, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);
        h.handleMessage(s, new TextMessage(audioStart(sid, "old-segment")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertTrue(started.await(1, TimeUnit.SECONDS));

        // A new recording may overwrite mutable connection fields while the old turn is processing.
        h.handleMessage(s, new TextMessage(audioStart(sid, "new-segment")));
        h.handleMessage(s, new TextMessage(
                "{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"old-segment\"}}"));

        assertNotNull(processingUtterance.get(), "processing 快照应已记录在途 utteranceId");
        assertFalse(futureCancelled.get(), "cancel_turn 是拦截而非取消：provider future 不被取消");
        Thread.sleep(100); // 等 void 收敛 + 工作线程收尾
        assertNoErrorAndOnlyPreRevocationPendingFor(s, "old-segment");
    }

    // ---------- D10b 补充:下行预算耗尽 ----------

    @Test
    void downlinkBudgetExhaustionReportsExplicitError() throws Exception {
        // D16a 盘点补测:下行预算耗尽必须明确失败(DOWNLINK_OVERLOADED),不静默丢弃
        java.util.concurrent.atomic.AtomicInteger synthCalls = new java.util.concurrent.atomic.AtomicInteger();
        TtsProvider bigAudio = (text, ctx) -> {
            synthCalls.incrementAndGet();
            return Reply.ofAudio("audio/wav", new byte[1024]); // 编码后大于测试预算
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")), bigAudio, noopOffline(),
                registry, options().nluGraceMs(1500).maxAudioBytes(1_920_000)
                .connectionQuota(new com.autovoice.server.gateway.ConnectionQuota(4))
                .helloDeadlineMs(10_000).drainTimeoutMs(30_000).downlinkBudgetBytes(1024)
                .build()); // 原始音频恰好装满，编码后超限
        StubSession s = open(h);
        String sid = handshake(h, s);
        h.handleMessage(s, new TextMessage(
                "{\"type\":\"tts_request\",\"payload\":{\"sessionId\":\"" + sid
                        + "\",\"text\":\"你好\"}}"));

        JsonNode error = awaitType(s, "error");
        assertEquals("DOWNLINK_OVERLOADED", error.path("payload").path("code").asText(),
                "超出下行预算应明确报错,而不是静默丢弃片段");
        assertEquals(1, synthCalls.get(), "合成已发生(预算是发送侧保护)");
        h.close();
    }

    // ---------- D15a:明确恢复结果 ----------

    @Test
    void freshHandshakeReportsNewSessionState() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta"), 32);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(helloWithAuth("device-a", "ta")));

        JsonNode ready = parse(s.sent.get(0));
        assertEquals("new", ready.path("payload").path("sessionState").asText(),
                "无 sessionId 的首次握手应明确报告 new");
        assertFalse(ready.path("payload").has("navigationCandidatesValid"));
        h.close();
    }

    @Test
    void resumedSessionReportsResumedState() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta"), 32);
        StubSession first = open(h);
        receiveAndDrain(h, first, new TextMessage(helloWithAuth("device-a", "ta")));
        JsonNode ready = parse(first.sent.get(0));
        String sid = ready.path("payload").path("sessionId").asText();
        String token = ready.path("payload").path("resumeToken").asText();

        StubSession second = open(h);
        receiveAndDrain(h, second, new TextMessage(helloWithRecovery("device-a", "ta", sid, token)));

        JsonNode resumed = parse(second.sent.get(0));
        assertEquals("resumed", resumed.path("payload").path("sessionState").asText(),
                "合法恢复应明确报告 resumed");
        assertEquals(sid, resumed.path("payload").path("sessionId").asText());
        h.close();
    }

    @Test
    void expiredSessionReportsResetInsteadOfClosing() {
        TestClock clock = new TestClock(0);
        SessionRegistry clockRegistry = new SessionRegistry(clock, 60_000);
        VoiceGatewayHandler h = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")), ttsOk(), noopOffline(),
                clockRegistry, options().nluGraceMs(1500).authEnabled(true)
                .authDevices(Map.of("device-a", "ta")).maxAudioBytes(1_920_000)
                .connectionQuota(new com.autovoice.server.gateway.ConnectionQuota(4))
                .helloDeadlineMs(10_000).drainTimeoutMs(30_000).build());
        StubSession first = open(h);
        receiveAndDrain(h, first, new TextMessage(helloWithAuth("device-a", "ta")));
        JsonNode ready = parse(first.sent.get(0));
        String sid = ready.path("payload").path("sessionId").asText();
        String token = ready.path("payload").path("resumeToken").asText();

        clock.advance(61_000);
        StubSession after = open(h);
        receiveAndDrain(h, after, new TextMessage(helloWithRecovery("device-a", "ta", sid, token)));

        JsonNode reset = parse(after.sent.get(0));
        assertEquals("ready", reset.path("type").asText(), "过期会话应给 ready(而非直接关闭)");
        assertEquals("reset", reset.path("payload").path("sessionState").asText(),
                "过期会话应明确报告 reset,由客户端据此清理本地状态");
        assertNotEquals(sid, reset.path("payload").path("sessionId").asText(),
                "reset 应下发新会话 ID");
        h.close();
    }

    // ---------- D12a:排空 ----------

    @Test
    void drainingRejectsNewConnectionsAndCompletesWhenIdle() {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession before = open(h);
        assertNull(before.closeStatus, "排空前连接正常");

        h.beginDraining();
        assertTrue(h.drainComplete(), "无在途工作时排空立即完成");

        StubSession after = open(h);
        assertNotNull(after.closeStatus, "排空期间的新连接必须被拒绝");
        h.close();
    }

    @Test
    void drainingWaitsForInFlightTurnUntilItCompletes() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "drain-in-flight"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("done"), ""));
            }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().drainTimeoutMs(60_000).build());
        try {
            StubSession s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "drain-segment")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertTrue(started.await(2, TimeUnit.SECONDS));

            h.turnCoordinator().beginDraining();
            assertFalse(h.turnCoordinator().drainComplete(), "有在途轮次且未超时:排空未完成");
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!h.turnCoordinator().drainComplete() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(h.turnCoordinator().drainComplete(), "在途轮次完成后排空立即完成");
        } finally {
            release.countDown();
            h.close();
        }
    }

    // ---------- D10b:TTS 文本长度上限 ----------

    @Test
    void oversizedTtsRequestIsRejectedWithoutSynthesis() throws Exception {
        java.util.concurrent.atomic.AtomicInteger synthCalls = new java.util.concurrent.atomic.AtomicInteger();
        TtsProvider counting = (text, ctx) -> {
            synthCalls.incrementAndGet();
            return Reply.ofAudio("audio/wav", new byte[]{1, 2, 3});
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")), counting, noopOffline(),
                registry, options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);
        String longText = "字".repeat(501);

        h.handleMessage(s, new TextMessage(
                "{\"type\":\"tts_request\",\"payload\":{\"sessionId\":\"" + sid
                        + "\",\"text\":\"" + longText + "\"}}"));

        JsonNode error = awaitType(s, "error");
        assertEquals("TTS_TEXT_TOO_LONG", error.path("payload").path("code").asText());
        Thread.sleep(100); // 给潜在的合成任务一点时间(不应发生)
        assertEquals(0, synthCalls.get(), "超长文本不得进入合成");
        h.close();
    }

    // ---------- D10a:接入配额与 hello 截止 ----------

    private VoiceGatewayHandler quotaHandler(
            com.autovoice.server.gateway.ConnectionQuota quota, long helloDeadlineMs) {
        return new VoiceGatewayHandler(new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")),
                ttsOk(), noopOffline(), registry, options().nluGraceMs(1500).authEnabled(true)
                .authDevices(Map.of("device-a", "ta")).maxAudioBytes(1_920_000)
                .connectionQuota(quota).helloDeadlineMs(helloDeadlineMs).drainTimeoutMs(30_000).build());
    }

    @Test
    void perDeviceQuotaRejectsExcessConnections() {
        var quota = new com.autovoice.server.gateway.ConnectionQuota(1);
        VoiceGatewayHandler h = quotaHandler(quota, 10_000);
        StubSession first = open(h);
        receiveAndDrain(h, first, new TextMessage(helloWithAuth("device-a", "ta")));
        assertEquals("ready", parse(first.sent.get(0)).get("type").asText());

        StubSession second = open(h);
        receiveAndDrain(h, second, new TextMessage(helloWithAuth("device-a", "ta")));

        JsonNode error = parse(second.sent.get(0));
        assertEquals("TOO_MANY_CONNECTIONS", error.path("payload").path("code").asText());
        assertNotNull(second.closeStatus, "超配额的设备连接应被关闭");
        h.close();
    }

    @Test
    void helloDeadlineEnforcementClosesAndRestoresQuotaDeterministically() {
        // 不依赖调度计时(CI 负载下调度延迟不可控):将调度截止设为足够长避免后台定时器抢跑,
        // 再通过包私有状态显式置为已过期并触发截止检查,确定性验证"未过期不关闭 / 过期关闭并归还配额 / 幂等"。
        var quota = new com.autovoice.server.gateway.ConnectionQuota(4);
        VoiceGatewayHandler h = quotaHandler(quota, 60_000);
        StubSession silent = open(h);
        assertEquals(1, quota.activeFor(""), "建连即占用匿名配额");

        h.handshake().enforceHelloDeadline(silent);
        assertNull(silent.closeStatus, "未到截止时刻不得提前关闭");
        assertEquals(1, quota.activeFor(""), "未到截止时刻配额保持占用");

        h.handshake().connection(silent).helloDeadlineNanos = System.nanoTime() - 1;
        h.handshake().enforceHelloDeadline(silent);

        assertNotNull(silent.closeStatus, "静默连接在截止检查时被关闭");
        assertEquals(0, quota.activeFor(""), "关闭后归还配额");
        h.handshake().enforceHelloDeadline(silent); // 幂等:已关闭再触发无副作用
        assertEquals(0, quota.activeFor(""), "重复触发不得重复归还");
        h.close();
    }

    @Test void removedConnectionReturnsQuotaBeforeBlockingUpstreamCleanup() throws Exception {
        var quota = new com.autovoice.server.gateway.ConnectionQuota(4);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            public String id() { return "cleanup-gate"; }
            public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink sink,
                    com.autovoice.server.contracts.OnlineAsrSink asr) {
                return new OnlineSpeechStream() {
                    public void append(byte[] bytes) {}
                    public CompletableFuture<OnlineSpeechResult> finish() { return new CompletableFuture<>(); }
                    public void cancel() { cleanup(); }
                };
            }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            private void cleanup() {
                entered.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            }
        };
        var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().nluGraceMs(1500).maxAudioBytes(1_920_000)
                .connectionQuota(quota).helloDeadlineMs(10_000).drainTimeoutMs(30_000).build());
        var first = open(h);
        var second = open(h);
        var sid = handshake(h, first);
        h.handleMessage(first, new TextMessage(audioStart(sid, "cleanup-segment")));
        var closing = CompletableFuture.runAsync(() -> h.afterConnectionClosed(first, CloseStatus.NORMAL));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            h.afterConnectionClosed(first, CloseStatus.NORMAL);
            assertEquals(1, quota.activeFor(""), "removed connection cannot retain quota while external cleanup blocks");
        } finally {
            release.countDown(); closing.get(3, TimeUnit.SECONDS);
            h.afterConnectionClosed(second, CloseStatus.NORMAL); h.close();
        }
    }

    @Test void handlerDestructionReturnsAnonymousAndAuthenticatedQuotaOnce() throws Exception {
        var quota = new com.autovoice.server.gateway.ConnectionQuota(4);
        var h = quotaHandler(quota, 10_000);
        var anonymous = open(h); var authenticated = open(h);
        receiveAndDrain(h, authenticated, new TextMessage(helloWithAuth("device-a", "ta")));
        assertEquals(1, quota.activeFor("")); assertEquals(1, quota.activeFor("device-a"));
        h.close();
        assertEquals(0, quota.activeFor("")); assertEquals(0, quota.activeFor("device-a"));
        h.afterConnectionClosed(anonymous, CloseStatus.NORMAL);
        h.afterConnectionClosed(authenticated, CloseStatus.NORMAL);
        assertEquals(0, quota.activeFor("")); assertEquals(0, quota.activeFor("device-a"));
    }

    @Test
    void handshakeWithinDeadlineIsNotClosed() throws Exception {
        var quota = new com.autovoice.server.gateway.ConnectionQuota(4);
        VoiceGatewayHandler h = quotaHandler(quota, 300);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(helloWithAuth("device-a", "ta")));
        Thread.sleep(400); // 超过截止窗口
        assertNull(s.closeStatus, "已完成握手的连接不受 hello 截止影响");
        assertEquals(1, quota.activeFor("device-a"), "配额应记在设备主体上");
        h.close();
    }

    // ---------- D05a:导航候选在输出准入后提交 ----------

    private static com.autovoice.server.contracts.dialogue.Reply chooseCandidatesReply() {
        String candidates = "[{\"poiname\":\"天府机场\",\"lat\":30.1,\"lon\":120.1}]";
        return com.autovoice.server.contracts.dialogue.Reply.ofAction(
                Intent.of("1.0", "navigation", "choose_destination",
                        Map.of("candidates",
                                com.autovoice.server.contracts.SlotValue.stringValue(candidates)),
                        0.95, "llm.tool", null),
                "请选择地点");
    }

    @Test
    void oldDraftIntentCannotExecuteOnEitherProtocolVersion() throws Exception {
        Intent intent = Intent.of("1.0", "navigation", "draft_trip", Map.of(), 1, "model", null);
        try (var handler = newHandler(asr("先去学校，再去超市，最后回家"),
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofAction(intent, "请查看行程草稿")),
                ttsOk())) {
            for (String version : List.of("1.1", "1.2")) {
                StubSession socket = open(handler);
                receiveAndDrain(handler, socket, new TextMessage(hello().replace("1.1", version)));
                JsonNode ready = awaitType(socket, "ready").path("payload");
                String sid = ready.path("sessionId").asText();
                handler.handleMessage(socket, new TextMessage(audioStart(sid)));
                handler.handleMessage(socket, new BinaryMessage(new byte[]{1}));
                handler.handleMessage(socket, new TextMessage(audioEnd(sid)));

                JsonNode reply = awaitType(socket, "reply").path("payload");
                assertEquals("text", reply.path("kind").asText());
                assertFalse(reply.has("intent"));
            }
        }
    }

    @Test
    void olderClientNeverReceivesRoutePreviewAsOrdinaryDestinationSelection() throws Exception {
        Reply base = chooseCandidatesReply();
        Intent intent = base.intent();
        var slots = new java.util.LinkedHashMap<>(intent.slots());
        slots.put("routePreviewPreference", com.autovoice.server.contracts.SlotValue.stringValue("DEFAULT"));
        Reply preview = Reply.ofAction(Intent.of("1.0", "navigation", "choose_destination",
                slots, 1, "navigation.resolve", intent.rawSemantic()), base.speakText());
        var handler = new VoiceGatewayHandler(new ClassicOnlineSpeechProvider(
                asr("去机场需要多久"), (text, context) -> CompletableFuture.completedFuture(preview)),
                ttsOk(), noopOffline(), registry, options().nluGraceMs(1500).maxAudioBytes(1_920_000).build());
        try {
            var socket = open(handler);
            String sid = handshake(handler, socket);
            handler.handleMessage(socket, new TextMessage(audioStart(sid, "legacy-route")));
            handler.handleMessage(socket, new BinaryMessage(new byte[]{1}));
            handler.handleMessage(socket, new TextMessage(audioEnd(sid)));
            var reply = awaitType(socket, "reply").path("payload");
            assertEquals("text", reply.path("kind").asText());
            assertTrue(reply.path("text").asText().contains("不支持在线导航"));
            assertTrue(reply.path("intent").isMissingNode());
        } finally {
            handler.close();
        }
    }

    @Test
    void proposalNegotiationFreezesContextAndPublishesExactlyOneFinalFrame() throws Exception {
        for (boolean streamed : List.of(false,true)) {
            var available = new AtomicBoolean(true);
            List<String> telemetry = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<NavigationTurns.Input> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
            NavigationTurns turns = new NavigationTurns() {
                public boolean available() { return available.get(); }
                public CompletableFuture<Reply> complete(SessionContext context,String text,String id,LlmProvider model) {
                    var input = (Input)context.attrs().get(INPUT);
                    observed.add(input);
                    return CompletableFuture.completedFuture(Reply.ofNavigation(new Reply.NavigationProposal(input.turnId(),input.base(),
                            "RESOLVED","NAVIGATE",List.of(),List.of(),"q",
                            List.of(Map.of("stopId","s","missing","展馆")))));
                }
                public CompletableFuture<Map<String,Object>> query(Connection connection,Map<String,Object> request) {
                    var result = new java.util.LinkedHashMap<String,Object>(request);
                    result.remove("stopIds");
                    result.remove("refinement");
                    result.put("status","EXPIRED");
                    return CompletableFuture.completedFuture(result);
                }
            };
            AsrProvider recognizer = streamed ? (StreamingAsrProvider)(ctx,sink) -> new StreamingAsrSession() {
                public void append(byte[] pcm) {}
                public void cancel() {}
                public CompletableFuture<String> finish() {
                    sink.onResult("导航到展馆",true);
                    return CompletableFuture.completedFuture("导航到展馆");
                }
            } : asr("导航到展馆");
            var online = new ClassicOnlineSpeechProvider(recognizer,(text,ctx)->{
                throw new AssertionError("unexpected legacy model");
            });
            var preview = new NavigationRoutePreview() {
                public boolean available() { return true; }
                public CompletableFuture<Result> plan(Request request) {
                    return CompletableFuture.completedFuture(Result.failure(request.operationId(),Status.NO_ROUTE));
                }
            };
            try (var handler = new VoiceGatewayHandler(online,ttsOk(),noopOffline(),registry,GatewayOptions.builder()
                    .navigationTurns(turns).routePreview(preview)
                    .recorder((id,event) -> telemetry.add(event.payload().toString())).build())) {
                var socket = open(handler);
                var hello = new TextMessage(GatewayCodec.encode("hello",Map.of("protocolVersion","1.2",
                        "client","test","capabilities",List.of("navigation_proposal_v1","navigation_route_preview","text_recognition_v1"))));
                receiveAndDrain(handler, socket,hello);
                var ready = awaitType(socket,"ready").path("payload");
                String sid = ready.path("sessionId").asText();
                assertTrue(ready.path("capabilities").toString().contains("navigation_proposal_v1"));
                available.set(false);
                synchronized (socket.sent) { socket.sent.clear(); }
                receiveAndDrain(handler, socket,new TextMessage(hello()));
                assertEquals(ready.path("capabilities"),awaitType(socket,"ready").at("/payload/capabilities"));
                var other = open(handler);
                receiveAndDrain(handler, other,hello);
                assertFalse(awaitType(other,"ready").at("/payload/capabilities").toString().contains("navigation_proposal_v1"));
                assertEquals(1,telemetry.stream().filter(t -> t.contains("protocol=navigation_proposal_v1")).count());
                assertEquals(1,telemetry.stream().filter(t -> t.contains("protocol=declined")).count());
                assertFalse(telemetry.toString().contains(sid));
                var start = MAPPER.readTree(audioStart(sid,"seg-audio"));
                var ctx = ((com.fasterxml.jackson.databind.node.ObjectNode)start.path("payload"))
                        .putObject("navigationContext").put("turnId","audio").put("expectationId","expected");
                ctx.putObject("base").put("taskId","n").put("revision",2).put("interactionId","choice");
                handler.handleMessage(socket,new TextMessage(start.toString()));
                handler.handleMessage(socket,new BinaryMessage(new byte[]{1,2}));
                handler.handleMessage(socket,new TextMessage(audioEnd(sid)));
                var result = awaitType(socket,streamed ? "audio_reply_end" : "reply").path("payload");
                assertEquals("audio",result.at("/navigationProposal/turnId").asText());
                assertEquals("choice",result.at("/navigationProposal/base/interactionId").asText());
                assertFalse(telemetry.toString().contains("导航到展馆"));
                assertFalse(result.has("intent") || result.has("speakText") || result.has("actionId"));
                assertNull(findTextFrame(socket,streamed ? "reply" : "audio_reply_end"));
                var text = MAPPER.readTree(textRequest(sid,"text-id","seg-text","导航到展馆"));
                handler.handleMessage(socket,new TextMessage(text.toString()));
                assertEquals("CONTEXT_MISSING",awaitType(socket,"error").at("/payload/code").asText());
                ((com.fasterxml.jackson.databind.node.ObjectNode)text.path("payload"))
                        .putObject("navigationContext").put("turnId","text").putNull("base");
                handler.handleMessage(socket,new TextMessage(text.toString()));
                assertTrue(awaitReplyFor(socket,"seg-text").at("/payload/navigationProposal/base").isNull());
                assertEquals(2,observed.size());
                assertNull(observed.getLast().base());
                handler.handleMessage(socket,new TextMessage(TestFixtures.read("gateway-navigation-proposal-refine.json")
                        .replace("session-1",sid)));
                assertEquals("EXPIRED",awaitType(socket,"navigation_query_result").at("/payload/status").asText());
                handler.handleMessage(socket,new TextMessage(TestFixtures.read("gateway-navigation-proposal-preview.json")
                        .replace("demo-1",sid)));
                assertEquals("t2",awaitType(socket,"navigation_route_preview_result").at("/payload/navigationContext/turnId").asText());
            }
        }
    }

    @Test
    void previewWithoutNegotiationCannotReachProvider() throws Exception {
        var requests = new AtomicInteger();
        var preview = new NavigationRoutePreview() {
            @Override public boolean available() { return true; }
            @Override public CompletableFuture<Result> plan(Request value) {
                requests.incrementAndGet();
                return CompletableFuture.completedFuture(Result.failure(value.operationId(),Status.NO_ROUTE));
            }
        };
        var online = new ClassicOnlineSpeechProvider(asr(""),(text,ctx)->CompletableFuture.completedFuture(Reply.ofText("")));
        try (var handler = new VoiceGatewayHandler(online,ttsOk(),noopOffline(),registry,
                GatewayOptions.builder().routePreview(preview).build())) {
            var socket = open(handler);
            String sid = handshake(handler,socket);
            handler.handleMessage(socket,new TextMessage(TestFixtures.read("gateway-navigation-route-preview.json")
                    .replace("demo-1",sid)));
            assertEquals(0,requests.get());
            assertEquals("UNSUPPORTED_CAPABILITY",awaitType(socket,"error").at("/payload/code").asText());
        }
    }

    @Test
    void routePreviewIsSessionScopedAndRepliesOnlyWithTheMatchingPlan() throws Exception {
        var pending = new CompletableFuture<NavigationRoutePreview.Result>();
        var request = new AtomicReference<NavigationRoutePreview.Request>();
        var firstAttempt = new AtomicBoolean(true);
        var service = new NavigationRoutePreview() {
            @Override public boolean available() { return true; }

            @Override public CompletableFuture<Result> plan(Request value) {
                request.set(value);
                if (firstAttempt.getAndSet(false)) throw new IllegalStateException("temporary failure");
                return pending;
            }
        };
        var handler = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(asr(""), (text, context) ->
                        CompletableFuture.completedFuture(Reply.ofText(""))),
                ttsOk(), noopOffline(), registry, options().nluGraceMs(1500).maxAudioBytes(1_920_000)
                .connectionQuota(new com.autovoice.server.gateway.ConnectionQuota(2))
                .helloDeadlineMs(5000).drainTimeoutMs(5000).routePreview(service).build());
        try {
            var socket = open(handler);
            JsonNode hello = parse(new TextMessage(hello()));
            ((com.fasterxml.jackson.databind.node.ObjectNode) hello.path("payload"))
                    .putArray("capabilities").add("navigation_route_preview");
            receiveAndDrain(handler, socket, new TextMessage(hello.toString()));
            var ready = parse(socket.sent.getFirst()).path("payload");
            String sid = ready.path("sessionId").asText();
            assertTrue(ready.path("capabilities").toString().contains("navigation_route_preview"));
            String fixture = TestFixtures.read("gateway-navigation-route-preview.json");
            handler.handleMessage(socket, new TextMessage(fixture));
            assertNull(request.get());
            handler.handleMessage(socket, new TextMessage(fixture.replace("demo-1", sid)));
            assertEquals(NavigationRoutePreview.CoordinateSystem.WGS84, request.get().origin().coordinateSystem());
            assertEquals(NavigationRoutePreview.CoordinateSystem.GCJ02, request.get().destination().coordinateSystem());
            assertEquals("UNAVAILABLE", awaitType(socket, "navigation_route_preview_result")
                    .at("/payload/status").asText());
            synchronized (socket.sent) { socket.sent.clear(); }
            handler.handleMessage(socket, new TextMessage(fixture.replace("demo-1", sid)));
            assertNull(findTextFrame(socket, "navigation_route_preview_result"));
            pending.complete(NavigationRoutePreview.Result.failure(
                    request.get().operationId(), NavigationRoutePreview.Status.NO_ROUTE));
            var result = awaitType(socket, "navigation_route_preview_result").path("payload");
            assertEquals("route-op-1", result.path("operationId").asText());
            assertEquals("NO_ROUTE", result.path("status").asText());
            assertTrue(result.path("routes").isEmpty());
        } finally {
            handler.close();
        }
    }

    @Test
    void retiredSelectionCannotBeAdopted() throws Exception {
        try (var handler = newHandler(asr("第二个"), (text, ctx) -> {
            throw new AssertionError("selection must not reach model");
        }, ttsOk())) {
            var socket = open(handler);
            handshake(handler, socket);
            handler.handleMessage(socket, new TextMessage("""
                    {"type":"navigation_selection_start","payload":{"selectionId":"stale"}}
                    """));
            assertTrue(awaitType(socket, "error").at("/payload/message").asText().contains("unknown gateway message"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "今天天气,今天多云,今天多云",
            "x,已为您打开车窗,请再说一次需要的车辆操作",
            "打开空调。,已为你打开车窗,请再说一次需要的车辆操作"
    })
    void nonAirconOfflineHitEmitsPendingFrameBeforeLlmDecision(String input, String generated, String expected)
            throws InterruptedException {
        // B5: pending precedes the final decision even if ungrounded completion text needs clarification.
        VoiceGatewayHandler h = newHandler(asr(input), slowLlm(300, generated), ttsOk(), TurnRecognizer.NONE);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(hello()));
        String sid = parse(s.sent.get(0)).get("payload").get("sessionId").asText();
        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));

        // pending 在 LLM 完成前同步下发（offline 已完成 + LLM 未 done → 立即发占位事件）
        awaitSent(s, 6); // ready + ASR 成立 + ASR 文本 + pending + decision + reply
        assertEquals("asr_turn_started", parse(s.sent.get(1)).get("type").asText());
        assertEquals("asr_partial", parse(s.sent.get(2)).get("type").asText());
        JsonNode pending = parse(s.sent.get(3));
        assertEquals("pending", pending.get("type").asText());
        assertEquals("seg-1", pending.get("payload").get("segmentId").asText(),
                "pending 应回显 audio_start 的 segmentId（端侧按话语对账）");
        assertEquals("正在处理，请稍候", pending.get("payload").get("text").asText());

        // 最终结果不受 pending 影响：decision 先行、reply 照常（空调离线命中路径无 pending，见上一用例）
        assertEquals("decision", parse(s.sent.get(4)).get("type").asText());
        JsonNode reply = parse(s.sent.get(5));
        assertEquals("reply", reply.get("type").asText());
        assertEquals(expected, reply.get("payload").get("speakText").asText());
        assertFalse(reply.get("payload").hasNonNull("intent"));
    }

    @Test void traditionalCloudCommandSurvivesDeniedModelInput() throws Exception {
        String input = "打开空调然后讲政治";
        var calls = new AtomicInteger();
        try (var h = newHandler(asr(input), (text, ctx) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("bad"));
        }, ttsOk(), hitOffline(input))) {
            var s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "command")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1,2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            var reply = awaitReplyFor(s, "command").path("payload");
            assertEquals("power_on", reply.path("intent").path("intent").asText());
            assertFalse(reply.toString().contains(input));
            h.handleMessage(s, new TextMessage(textRequest(sid, "nlu-t", "nlu-text", input)));
            var typed = awaitReplyFor(s, "nlu-text").path("payload");
            assertEquals("power_on", typed.path("intent").path("intent").asText());
            assertFalse(typed.toString().contains(input));
            assertEquals(0, calls.get());
        }
    }

    @Test void safetyStreamingAsrAllowsNluMissButBlocksLlmAndEcho() throws Exception {
        var calls = new AtomicInteger();
        var nluCalls = new AtomicInteger();
        StreamingAsrProvider streaming = (ctx, sink) -> new StreamingAsrSession() {
            public void append(byte[] bytes) { sink.onTurnEstablished(); }
            public CompletableFuture<String> finish() {
                sink.onResult("美国总统", true);
                return CompletableFuture.completedFuture("美国总统");
            }
            public void cancel() {}
        };
        try (var h = newHandler(streaming, (text, ctx) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("bad"));
        }, ttsOk(), (turnId, text, turnContext) -> {
            nluCalls.incrementAndGet();
            return CompletableFuture.completedFuture(java.util.Optional.empty());
        })) {
            var s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "stream")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertRefusal(awaitReplyFor(s, "stream"));
            assertEquals(1, nluCalls.get());
            assertNull(findTextFrame(s, "asr_partial"));
            assertEquals(0, calls.get());
        }
    }

    @Test void safetyClassicSpeechDoesNotTrustLlmReturningAudio() throws Exception {
        try (var h = newHandler(asr("晚安"), (text, ctx) ->
                CompletableFuture.completedFuture(Reply.ofAudio("audio/wav", WAV, "晚安", null)), ttsOk())) {
            var s = open(h);
            var sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "classic")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertRefusal(awaitReplyFor(s, "classic"));
        }
    }

    @Test void safetyGeneralModelOutputReplacedWithoutLeakingPartial() throws Exception {
        try (var h = newHandler(asr("讲个笑话"), llm("先说一段，然后谈政治"), ttsOk())) {
            var s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(audioStart(sid, "model")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertRefusal(awaitReplyFor(s, "model"));
            assertNull(findTextFrame(s, "reply_partial"));
            assertNull(findTextFrame(s, "audio_reply_start"));
        }
    }

    @Test void blockedInputsReachTraditionalNluOnlyAndAreNotEchoed() throws Exception {
        var calls = new AtomicInteger();
        var nluCalls = new AtomicInteger();
        try (var h = newHandler(asr("说说政 治领袖"), (t, ctx) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("已找到目的地"));
        }, ttsOk(), (turnId, text, turnContext) -> {
            nluCalls.incrementAndGet();
            return CompletableFuture.completedFuture(java.util.Optional.empty());
        })) {
            var s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(textRequest(sid, "r1", "s1", "导航到民族大道，再谈种族歧视")));
            assertRefusal(awaitReplyFor(s, "s1"));
            h.handleMessage(s, new TextMessage(textRequest(sid, "r-semantic", "s-semantic", "白宫里谁在当家")));
            assertRefusal(awaitReplyFor(s, "s-semantic"));
            h.handleMessage(s, new TextMessage(audioStart(sid, "s2")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertRefusal(awaitReplyFor(s, "s2"));
            assertEquals(0, calls.get());
            assertEquals(3, nluCalls.get());
            assertNull(findTextFrame(s, "asr_partial"));
            h.handleMessage(s, new TextMessage(textRequest(sid, "r3", "s3", "导航到民族大道")));
            assertEquals("已找到目的地", awaitReplyFor(s, "s3").at("/payload/text").asText());
            assertEquals(1, calls.get());
            assertEquals(4, nluCalls.get());
        }
    }

    @Test void safetyRemovesActionEvenWhenOnlyItsArgumentsAreBlocked() throws Exception {
        var intent = Intent.of("1.0", "navigation", "navigate",
                Map.of(), 1.0, "llm", "种族主义");
        try (var h = newHandler(asr("你好"), (t, ctx) ->
                CompletableFuture.completedFuture(Reply.ofAction(intent, "出发吧")), ttsOk())) {
            var s = open(h);
            String sid = handshake(h, s);
            h.handleMessage(s, new TextMessage(textRequest(sid, "r1", "a1", "去车站")));
            assertRefusal(awaitReplyFor(s, "a1"));
        }
    }

    @Test void safetyReplacesIndependentTtsBeforeSynthesis() throws Exception {
        var spoken = new AtomicReference<String>();
        try (var h = newHandler(asr("x"), llm("ok"), (text, ctx) -> {
            spoken.set(text);
            return Reply.ofAudio("audio/wav", WAV);
        })) {
            var s = open(h);
            handshake(h, s);
            h.handleMessage(s, new TextMessage(ttsRequest("请读一下政.治新闻", "t1")));
            assertEquals("不支持这个问题，换个别的吧。", awaitType(s, "tts_response").at("/payload/text").asText());
            assertEquals("不支持这个问题，换个别的吧。", spoken.get());
        }
    }

    private static void assertRefusal(JsonNode frame) {
        JsonNode payload = frame.path("payload");
        assertEquals("text", payload.path("kind").asText());
        assertEquals("不支持这个问题，换个别的吧。", payload.path("text").asText());
        assertEquals("不支持这个问题，换个别的吧。", payload.path("speakText").asText());
        for (String field : List.of("intent", "actionId", "dataBase64", "dialogue", "asrText"))
            assertFalse(payload.has(field), field);
    }

    // ---------- 独立 TTS 链路（tts_request/tts_response，TTS 解耦） ----------

    @Test
    void ttsRequestAfterHandshakeSendsTtsResponse() throws InterruptedException {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        handshake(h, s);

        h.handleMessage(s, new TextMessage(ttsRequest("好的，空调已打开", "tts-1")));

        awaitSent(s, 2);
        assertEquals(2, s.sent.size(), "ready + tts_response");
        JsonNode res = parse(s.sent.get(1));
        assertEquals("tts_response", res.get("type").asText());
        JsonNode p = res.get("payload");
        assertEquals("audio/wav", p.get("mime").asText());
        assertArrayEquals(WAV, Base64.getDecoder().decode(p.get("dataBase64").asText()));
        assertEquals("好的，空调已打开", p.get("text").asText(), "tts_response 应回显请求文本");
        assertEquals("tts-1", p.get("segmentId").asText(), "tts_response 应回显请求 segmentId");
    }

    @Test
    void ttsRequestBeforeHandshakeIgnored() {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        h.handleMessage(s, new TextMessage(ttsRequest("打开空调", null)));
        assertEquals(0, s.sent.size(), "未握手时 tts_request 不处理");
    }

    @Test
    void ttsFailureSendsTtsFailedErrorWithoutClosing() throws InterruptedException {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"),
                (text, ctx) -> {
                    throw new RuntimeException("tts down");
                });
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(ttsRequest("打开空调", "tts-9")));
        awaitSent(s, 2);
        JsonNode error = parse(s.sent.get(1));
        assertEquals("error", error.get("type").asText());
        assertEquals("TTS_FAILED", error.get("payload").get("code").asText());
        assertEquals("tts-9", error.get("payload").get("segmentId").asText(),
                "TTS 错误应回显 tts_request 的 segmentId");

        // 连接仍可用：错误不关连接，后续语音轮次照常
        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-2")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 6);
        assertEquals(6, s.sent.size(),
                "TTS 失败后连接仍可继续语音轮次（ready+error+ASR成立+文本+decision+reply）");
    }

    @Test
    void ttsRequestDoesNotBlockWebSocketMessageThread() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), (text, ctx) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return Reply.ofAudio("audio/wav", WAV);
        });
        StubSession s = open(h);
        handshake(h, s);

        long started = System.nanoTime();
        h.handleMessage(s, new TextMessage(ttsRequest("打开空调", "tts-async")));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(elapsedMs < 200, "tts_request 应只入队，不在 WebSocket 收包线程等待合成");
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertEquals(1, s.sent.size(), "合成未完成前只有 ready");
        release.countDown();
        awaitSent(s, 2);
        assertEquals("tts_response", parse(s.sent.get(1)).get("type").asText());
    }

    @Test
    void oversizedAudioIsRejectedBeforeAsr() {
        AtomicInteger asrCalls = new AtomicInteger();
        AsrProvider countingAsr = (pcm, ctx) -> {
            asrCalls.incrementAndGet();
            return "x";
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(countingAsr, llm("LLM")), ttsOk(), noopOffline(), registry,
                options().nluGraceMs(1500).maxAudioBytes(3).build());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "too-big")));
        receiveAndDrain(h, s, new BinaryMessage(new byte[]{1, 2, 3, 4}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));

        assertEquals(2, s.sent.size(), "ready + AUDIO_TOO_LARGE");
        JsonNode error = parse(s.sent.get(1));
        assertEquals("AUDIO_TOO_LARGE", error.get("payload").get("code").asText());
        assertEquals("too-big", error.get("payload").get("segmentId").asText());
        assertEquals(0, asrCalls.get(), "超限段不得进入 ASR");
    }

    // ---------- 降级路径 ----------

    @Test
    void asrFailureSendsFallbackDecisionAndTextReply() throws InterruptedException {
        VoiceGatewayHandler h = newHandler((pcm, ctx) -> {
            throw new AsrException("asr down");
        }, llm("LLM"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid)));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 3);
        JsonNode decision = parse(s.sent.get(1));
        assertEquals("asr_failed_fallback", decision.get("payload").get("reason").asText());

        JsonNode reply = parse(s.sent.get(2));
        JsonNode p = reply.get("payload");
        assertEquals("text", p.get("kind").asText());
        assertEquals("网络开小差了，请稍后再试", p.get("speakText").asText());
        assertFalse(p.has("intent"));
    }

    // ---------- 非法消息 → error ----------

    @Test
    void badJsonSendsError() {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage("not json"));
        JsonNode error = parse(s.sent.get(0));
        assertEquals("error", error.get("type").asText());
        assertEquals("INTERNAL", error.get("payload").get("code").asText());
    }

    @Test
    void malformedEnvelopeCannotClaimRecordingSegment() throws Exception {
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-1")));
        receiveAndDrain(h, s, new TextMessage("not json"));

        assertEquals(2, s.sent.size(), "ready + error");
        JsonNode error = parse(s.sent.get(1));
        assertEquals("error", error.get("type").asText());
        assertEquals("INTERNAL", error.get("payload").get("code").asText());
        assertFalse(error.get("payload").has("segmentId"));
        assertEquals(sid, error.get("payload").get("sessionId").asText());
        h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitReplyFor(s, "seg-1");
        assertEquals(1, terminals(s, "seg-1").size());
    }

    @Test
    void helloWithoutSessionIdGetsReadyWithAdoptedSession() {
        // 协议意图：sessionId 服务端权威，客户端 hello 不预生成（gateway-client 按此发送）——
        // 缺 sessionId 是合法 hello，服务端采纳/生成 sessionId 并回 ready
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage("{\"type\":\"hello\",\"payload\":{\"client\":\"autovoice-android\",\"protocolVersion\":\"1.0\"}}"));
        assertEquals(1, s.sent.size());
        JsonNode ready = parse(s.sent.get(0));
        assertEquals("ready", ready.get("type").asText());
        String sid = ready.get("payload").get("sessionId").asText();
        assertNotNull(sid);
        assertNotNull(registry.get(sid), "服务端应已创建会话");
    }

    @Test
    void helloMissingClientSendsBadHelloError() {
        // client 仍必填（协议 §3.1）：缺 client 的 hello 是非法握手
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage("{\"type\":\"hello\",\"payload\":{\"protocolVersion\":\"1.0\"}}"));
        JsonNode error = parse(s.sent.get(0));
        assertEquals("error", error.get("type").asText());
        assertEquals("BAD_HELLO", error.get("payload").get("code").asText());
    }

    // ---------- 接入策略（M1）：鉴权 / 连接上限 ----------

    @Test
    void authEnabledWithValidTokenGetsReady() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("demo-1", "tok"), 32);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(helloWithAuth("demo-1", "tok")));

        assertEquals(1, s.sent.size());
        assertEquals("ready", parse(s.sent.get(0)).get("type").asText());
        assertNull(s.closeStatus, "鉴权通过不应关闭连接");
    }

    @Test
    void authEnabledWithWrongTokenRejectsWithBadAuth() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("demo-1", "tok"), 32);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(helloWithAuth("demo-1", "wrong")));

        assertEquals(1, s.sent.size());
        JsonNode error = parse(s.sent.get(0));
        assertEquals("error", error.get("type").asText());
        assertEquals("BAD_AUTH", error.get("payload").get("code").asText());
        assertNotNull(s.closeStatus, "鉴权失败应关闭连接");
        assertEquals(4001, s.closeStatus.getCode());
    }

    @Test
    void authEnabledRejectsLegacyHelloWithoutCredentials() {
        // 共享 fixture 的 hello（无 deviceId/authToken）在鉴权开启时应被拒——旧客户端需升级
        VoiceGatewayHandler h = newAuthHandler(Map.of("demo-1", "tok"), 32);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(TestFixtures.HELLO_JSON));

        JsonNode error = parse(s.sent.get(0));
        assertEquals("BAD_AUTH", error.get("payload").get("code").asText());
        assertEquals(4001, s.closeStatus.getCode());
    }

    @Test
    void authDisabledAcceptsLegacyHello() {
        // 鉴权默认关：fixture 老 hello 裸连兼容（现有全部测试路径回归）
        VoiceGatewayHandler h = newHandler(asr("x"), llm("LLM"), ttsOk());
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(TestFixtures.HELLO_JSON));
        assertEquals("ready", parse(s.sent.get(0)).get("type").asText());
        assertNull(s.closeStatus);
    }

    // ---------- D02a：会话所有权与恢复凭据 ----------

    @Test
    void authEnabledOtherDeviceCannotResumeSession() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta", "device-b", "tb"), 32);
        StubSession a = open(h);
        receiveAndDrain(h, a, new TextMessage(helloWithAuth("device-a", "ta")));
        JsonNode ready = parse(a.sent.get(0));
        String sid = ready.get("payload").get("sessionId").asText();
        String token = ready.get("payload").get("resumeToken").asText();

        StubSession b = open(h);
        receiveAndDrain(h, b, new TextMessage(helloWithRecovery("device-b", "tb", sid, token)));

        JsonNode error = parse(b.sent.get(0));
        assertEquals("error", error.get("type").asText());
        assertEquals("SESSION_RECOVER_DENIED", error.get("payload").get("code").asText());
        assertNotNull(b.closeStatus, "跨设备恢复应关闭连接");
    }

    @Test
    void authenticatedConnectionCannotSwitchPrincipalWithSecondHello() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta", "device-b", "tb"), 32);
        StubSession session = open(h);
        receiveAndDrain(h, session, new TextMessage(helloWithAuth("device-a", "ta")));
        assertEquals("ready", parse(session.sent.get(0)).get("type").asText());

        receiveAndDrain(h, session, new TextMessage(helloWithAuth("device-b", "tb")));

        JsonNode error = parse(session.sent.get(1));
        assertEquals("error", error.get("type").asText());
        assertEquals("PRINCIPAL_SWITCH_DENIED", error.get("payload").get("code").asText());
        assertNotNull(session.closeStatus);
    }

    @Test
    void repeatedHelloFromSamePrincipalIsIdempotentAtQuotaLimit() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta"), 1);
        StubSession session = open(h);
        receiveAndDrain(h, session, new TextMessage(helloWithAuth("device-a", "ta")));
        receiveAndDrain(h, session, new TextMessage(helloWithAuth("device-a", "ta")));

        assertNull(session.closeStatus);
        assertEquals("ready", parse(session.sent.get(1)).get("type").asText());
    }

    @Test
    void authEnabledExpiredSessionReportsReset() {
        // D15a 语义更新:过期会话改为明确返回 reset(ready + sessionState=reset),
        // 客户端据此清理本地状态并接着用新会话,不再需要断线重连
        TestClock clock = new TestClock(0);
        SessionRegistry clockRegistry = new SessionRegistry(clock, 60_000);
        VoiceGatewayHandler h = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")), ttsOk(), noopOffline(),
                clockRegistry, options().nluGraceMs(1500).authEnabled(true)
                .authDevices(Map.of("device-a", "ta")).build());
        StubSession a = open(h);
        receiveAndDrain(h, a, new TextMessage(helloWithAuth("device-a", "ta")));
        JsonNode ready = parse(a.sent.get(0));
        String sid = ready.get("payload").get("sessionId").asText();
        String token = ready.get("payload").get("resumeToken").asText();

        clock.advance(61_000);
        StubSession b = open(h);
        receiveAndDrain(h, b, new TextMessage(helloWithRecovery("device-a", "ta", sid, token)));

        JsonNode reset = parse(b.sent.get(0));
        assertEquals("ready", reset.get("type").asText());
        assertEquals("reset", reset.get("payload").get("sessionState").asText());
        assertNull(b.closeStatus, "reset 不应关闭连接");
    }

    @Test
    void authEnabledOwnerWithTokenResumesOwnSession() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta"), 32);
        StubSession first = open(h);
        receiveAndDrain(h, first, new TextMessage(helloWithAuth("device-a", "ta")));
        JsonNode ready = parse(first.sent.get(0));
        String sid = ready.get("payload").get("sessionId").asText();
        String token = ready.get("payload").get("resumeToken").asText();

        StubSession reconnected = open(h);
        receiveAndDrain(h, reconnected, new TextMessage(helloWithRecovery("device-a", "ta", sid, token)));

        JsonNode resumed = parse(reconnected.sent.get(0));
        assertEquals("ready", resumed.get("type").asText());
        assertEquals(sid, resumed.get("payload").get("sessionId").asText());
        assertEquals(token, resumed.get("payload").get("resumeToken").asText());
        assertNull(reconnected.closeStatus);
    }

    @Test
    void authEnabledUnknownSessionIdStartsOwnedSession() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("device-a", "ta"), 32);
        StubSession s = open(h);
        receiveAndDrain(h, s, new TextMessage(helloWithRecovery("device-a", "ta", "no-such-session", "whatever")));

        JsonNode ready = parse(s.sent.get(0));
        assertEquals("ready", ready.get("type").asText());
        assertNotEquals("no-such-session", ready.get("payload").get("sessionId").asText());
        assertFalse(ready.get("payload").get("resumeToken").asText().isBlank());
    }

    @Test
    void connectionLimitRejectsAdditionalConnection() {
        VoiceGatewayHandler h = newAuthHandler(Map.of("demo-1", "tok"), 1);
        StubSession first = open(h);
        receiveAndDrain(h, first, new TextMessage(helloWithAuth("demo-1", "tok")));
        assertEquals("ready", parse(first.sent.get(0)).get("type").asText(), "第一条连接正常握手");

        StubSession second = open(h);
        assertNotNull(second.closeStatus, "超限连接应被服务端关闭");
        assertEquals(4001, second.closeStatus.getCode());
        assertEquals("connection limit reached", second.closeStatus.getReason());
        assertTrue(second.sent.isEmpty(), "超限连接不应收到任何消息");
    }

    // ---------- audio_end 异步化（M2）：不占 WS 消息线程 + BUSY 拒收 ----------

    @Test
    void audioEndReturnsImmediatelyWhilePipelineRunsAsync() throws Exception {
        // 慢 pipeline（ASR 阻塞在工作线程）：audio_end 立即返回，WS 线程不被占死，
        // decision/reply 由工作线程在释放后下发（协议时序不变）
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        VoiceGatewayHandler h = newHandler((pcm, ctx) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return "把空调调到二十四度";
        }, llmAction(), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));

        assertTrue(entered.await(5, TimeUnit.SECONDS), "流水线应在工作线程启动");
        assertEquals(1, s.sent.size(), "处理中不应有 decision/reply（WS 线程未被占死，处理在后台）");

        release.countDown();
        awaitSent(s, 5);
        assertEquals("asr_turn_started", parse(s.sent.get(1)).get("type").asText());
        assertEquals("asr_partial", parse(s.sent.get(2)).get("type").asText());
        assertEquals("decision", parse(s.sent.get(3)).get("type").asText());
        assertEquals("reply", parse(s.sent.get(4)).get("type").asText());
        assertEquals("seg-1", parse(s.sent.get(4)).get("payload").get("segmentId").asText(),
                "异步回复应回显本段 segmentId");
    }

    @Test
    void binaryAudioFeedsStreamingAsrAndPublishesPartialBeforeAudioEnd() throws Exception {
        CountDownLatch appended = new CountDownLatch(1);
        StreamingAsrProvider streamingAsr = (ctx, sink) -> new StreamingAsrSession() {
            @Override public void append(byte[] pcm16k) {
                sink.onTurnEstablished();
                sink.onResult("今天天", false);
                appended.countDown();
            }
            @Override public CompletableFuture<String> finish() {
                sink.onResult("今天天气", true);
                return CompletableFuture.completedFuture("今天天气");
            }
            @Override public void cancel() { }
        };
        VoiceGatewayHandler h = newHandler(streamingAsr, llm("晴天"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-stream")));
        receiveAndDrain(h, s, new BinaryMessage(new byte[]{1, 2, 3, 4}));

        assertTrue(appended.await(1, TimeUnit.SECONDS));
        assertEquals(3, s.sent.size(), "audio_end 前应已分别下发 ASR 成立事件与 partial");
        assertEquals("asr_turn_started", parse(s.sent.get(1)).path("type").asText());
        JsonNode partial = parse(s.sent.get(2));
        assertEquals("asr_partial", partial.path("type").asText());
        assertEquals("今天天", partial.at("/payload/text").asText());
        assertFalse(partial.at("/payload/isFinal").asBoolean());

        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitSent(s, 6);
        assertEquals("asr_partial", parse(s.sent.get(3)).path("type").asText());
        assertTrue(parse(s.sent.get(3)).at("/payload/isFinal").asBoolean());
    }

    @Test
    void audioEndWhileProcessingQueuesOneCandidate() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstWritten = new CountDownLatch(1);
        VoiceGatewayHandler h = newHandler((pcm, ctx) -> {
            entered.countDown();
            try {
                // This case requires both replies. The opposite order is covered by revokeQueuedReply.
                var gate = pcm[0] == 2 ? firstWritten : release;
                assertTrue(gate.await(10, TimeUnit.SECONDS), "ASR barrier timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return "x";
        }, llm("LLM"), ttsOk());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertTrue(entered.await(5, TimeUnit.SECONDS), "流水线应在工作线程启动并进入 ASR");

        // A VAD candidate is retained behind the current turn instead of superseding or dropping it.
        h.handleMessage(s, new TextMessage(audioStart(sid, "seg-2")));
        h.handleMessage(s, new BinaryMessage(new byte[]{2}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertEquals(1, s.sent.size(), "未准入候选不得作废旧轮或产生 BUSY");

        assertNotNull(h.handshake().connection(s).turns.snapshot().queued());
        release.countDown();
        try {
            awaitReplyFor(s, "seg-1");
        } finally {
            firstWritten.countDown();
        }
        awaitReplyFor(s, "seg-2");
        assertFalse(s.sent.stream().map(VoiceGatewayHandlerTest::parse)
                .anyMatch(n -> "error".equals(n.path("type").asText())));
    }

    // ---------- 会话输出撤销（cancel_turn / superseded）+ processing 槽释放 ----------

    @Test
    void cancelTurnReleasesProcessingImmediately() throws InterruptedException {
        // 修复目标：cancel_turn 后撤销输出并释放等待，processing 槽毫秒级释放，
        // 下一段 audio_end 不再 BUSY；被取消段零帧、挂起的 provider future 未被取消
        AtomicBoolean futureCancelled = new AtomicBoolean();
        CountDownLatch firstStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt) {
                futureCancelled.set(true);
                return super.cancel(interrupt);
            }
        };
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, com.autovoice.server.contracts.SessionContext ctx, String uid) {
                if (calls.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    return pending; // 首段模型保持挂起，连接 worker 由输出撤销信号唤醒
                }
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("第二轮"), ""));
            }
            @Override public String id() { return "output-revocation-e2e"; }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-1", "utt-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertTrue(firstStarted.await(1, TimeUnit.SECONDS));

        long start = System.currentTimeMillis();
        h.handleMessage(s, new TextMessage(
                "{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"seg-1\"}}"));
        Thread.sleep(50); // 等工作线程处理输出撤销信号（留调度余量）

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-2", "utt-2")));
        h.handleMessage(s, new BinaryMessage(new byte[]{2}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        awaitReplyFor(s, "seg-2"); // seg-2 正常回复；被取消段零帧（无 BUSY）
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 800, "cancel 后下一段应立即处理（elapsed=" + elapsed + "ms），"
                + "不得等 SAFETY=" + SAFETY + " 兜底");
        assertFalse(futureCancelled.get(), "cancel_turn 是拦截而非取消：挂起的 provider future 不被取消");
        assertNoErrorAndOnlyPreRevocationPendingFor(s, "seg-1");
        JsonNode decision = findFrame(s, "decision");
        assertEquals("utt-2", decision.get("payload").get("utteranceId").asText());
    }

    @Test
    void committedCandidateSupersedesInFlightTurn() throws InterruptedException {
        CountDownLatch firstStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, com.autovoice.server.contracts.SessionContext ctx, String uid) {
                if (calls.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    return pending;
                }
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("第二轮"), ""));
            }
            @Override public String id() { return "supersede-e2e"; }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-1", "utt-1")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertTrue(firstStarted.await(1, TimeUnit.SECONDS));

        long start = System.currentTimeMillis();
        // audio_start/audio_end only queue the candidate. turn_commit is the admission boundary.
        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-2", "utt-2")));
        h.handleMessage(s, new BinaryMessage(new byte[]{2}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        h.handleMessage(s, new TextMessage(turnCommit("seg-2", "utt-2")));
        awaitReplyFor(s, "seg-2"); // seg-2 正常回复；被取代段零帧（无 BUSY）
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 800, "被取代的轮应立即让位（elapsed=" + elapsed + "ms），"
                + "不得等 SAFETY=" + SAFETY + " 兜底");
        assertNoErrorAndOnlyPreRevocationPendingFor(s, "seg-1");
        JsonNode decision = findFrame(s, "decision");
        assertEquals("utt-2", decision.get("payload").get("utteranceId").asText());
    }

    @Test
    void audioStartWithSameUtteranceIdQueuesForIdempotentReplay() throws InterruptedException {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, com.autovoice.server.contracts.SessionContext ctx, String uid) {
                firstStarted.countDown();
                return pending;
            }
            @Override public String id() { return "same-uid"; }
        };
        VoiceGatewayHandler h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().build());
        StubSession s = open(h);
        String sid = handshake(h, s);

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-r1", "utt-r")));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));
        assertTrue(firstStarted.await(1, TimeUnit.SECONDS));

        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-r2", "utt-r")));
        h.handleMessage(s, new BinaryMessage(new byte[]{2}));
        h.handleMessage(s, new TextMessage(audioEnd(sid)));

        List<WebSocketMessage<?>> snapshot;
        synchronized (s.sent) {
            snapshot = new ArrayList<>(s.sent); // 流式遍历必须持锁快照,避免与工作线程下行并发 CME
        }
        assertFalse(snapshot.stream().map(VoiceGatewayHandlerTest::parse)
                .anyMatch(n -> "error".equals(n.path("type").asText())),
                "同 utteranceId 重发进入候选队列，不应返回 BUSY");
        Thread.sleep(SAFETY + 200); // 等 SAFETY 兜底收敛在途轮，避免 worker 泄漏到其他测试
    }

    @Test void completedAudioIgnoresLateFinal() throws Exception { replayCompleted(false); }
    @Test void completedAudioIgnoresOldCommit() throws Exception { replayCompleted(true); }

    private void replayCompleted(boolean replay) throws Exception {
        var sink = new AtomicReference<com.autovoice.server.contracts.OnlineAsrSink>();
        var started = new CountDownLatch(1);
        var pending = new CompletableFuture<OnlineSpeechResult>();
        var cancels = new AtomicInteger();
        class Both implements OnlineSpeechProvider, OnlineTextProvider {
            public String id() { return "late-asr"; }
            public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink out,
                                                 com.autovoice.server.contracts.OnlineAsrSink asr) {
                sink.set(asr);
                return null;
            }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("first"), ""));
            }
            public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                started.countDown();
                return pending;
            }
            public void cancel(SessionContext ctx, String uid) {
                if ("second".equals(uid)) cancels.incrementAndGet();
            }
        }
        var h = new VoiceGatewayHandler(new Both(), ttsOk(), noopOffline(), registry, options().build());
        try {
            var socket = open(h);
            var sid = handshake(h, socket);
            h.handleMessage(socket, new TextMessage(audioStartWithUtteranceId(sid, "s1", "first")));
            h.handleMessage(socket, new BinaryMessage(new byte[]{1}));
            h.handleMessage(socket, new TextMessage(turnCommit("s1", "first")));
            h.handleMessage(socket, new TextMessage(audioEnd(sid)));
            awaitReplyFor(socket, "s1");
            h.handleMessage(socket, new TextMessage(textRequest(sid, "second", "s2", "test")));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 100; i++) {
                sink.get().onResult("late", true);
                if (replay) {
                    h.handleMessage(socket, new TextMessage(turnCommit("s1", "first")));
                    h.handleMessage(socket, new TextMessage(turnCommit("s2", "first")));
                }
            }
            assertNull(findTextFrame(socket, "asr_partial"));
            assertEquals(0, cancels.get());
            pending.complete(new OnlineSpeechResult(Reply.ofText("second"), ""));
            awaitReplyFor(socket, "s2");
            var state = h.handshake().connection(socket);
            state.connExecutor.submit(() -> {}).get(2, TimeUnit.SECONDS);
            var after = state.turns.snapshot();
            assertNull(after.processing());
            for (int i = 0; i < 100; i++) {
                h.handleMessage(socket, new TextMessage(turnCommit("s1", "first")));
                sink.get().onResult("late", true);
            }
            assertEquals(after, state.turns.snapshot());
            assertEquals(0, cancels.get());
        } finally { h.close(); }
    }

    static TextMessage terminalHello(boolean offer) throws Exception {
        var frame = MAPPER.readTree(hello());
        var caps = ((com.fasterxml.jackson.databind.node.ObjectNode) frame.get("payload")).putArray("capabilities");
        if (offer) caps.add("turn_terminal_v1");
        return new TextMessage(frame.toString());
    }

    @Test void terminalFrozenPerSocket() throws Exception {
        for (boolean enabled : new boolean[]{false, true}) {
            try (var h = new VoiceGatewayHandler(new HeldTurn(), ttsOk(), noopOffline(), registry,
                    options().turnTerminalEnabled(enabled).build())) {
                for (boolean offer : new boolean[]{false, true}) {
                    var s = open(h);
                    receiveAndDrain(h, s, terminalHello(offer));
                    receiveAndDrain(h, s, terminalHello(!offer));
                    for (int i = 0; i < 2; i++)
                        assertEquals(offer && enabled, parse(s.sent.get(i)).at("/payload/capabilities")
                                .toString().contains("turn_terminal_v1"));
                    String sid = parse(s.sent.get(1)).at("/payload/sessionId").asText();
                    capture(h, s, sid, "hold");
                    h.handleMessage(s, new TextMessage(audioEnd(sid)));
                    h.handleMessage(s, new TextMessage("""
                        {"type":"turn_terminal","payload":{"utteranceId":"hold","segmentId":"seg-hold","reason":"CANCELLED"}}
                        """));
                    h.handleMessage(s, new TextMessage(textRequest(sid, "r" + offer, "s", "test")));
                    awaitReplyFor(s, "s");
                    h.handleMessage(s, new TextMessage("""
                        {"type":"cancel_turn","payload":{"segmentId":"s"}}
                        """));
                    // The replacement reply can arrive before the old control receipt.
                    var state = h.handshake().connection(s);
                    state.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    GatewayWriteOrderTest.awaitWrites(state.writer);
                    synchronized (s.sent) {
                        var controls = s.sent.stream().map(VoiceGatewayHandlerTest::parse)
                                .filter(f -> "turn_terminal".equals(f.path("type").asText())).toList();
                        assertEquals(offer && enabled ? 1 : 0, controls.size());
                        if (!controls.isEmpty()) assertEquals("SUPERSEDED", controls.getFirst().at("/payload/reason").asText());
                    }
                }
            }
        }
    }

    @Test void terminalQueuedTimeoutDoesNotWaitForBlockedProvider() throws Exception {
        var release = new CountDownLatch(1);
        var provider = new HeldTurn() {
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                started.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return pending;
            }
        };
        try (var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().safetyTimeoutMs(500).turnTerminalEnabled(true).build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(true));
            String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
            capture(h, s, sid, "hold");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertTrue(provider.started.await(3, TimeUnit.SECONDS));
            capture(h, s, sid, "queued");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertEquals("TIMED_OUT", awaitType(s, "turn_terminal").at("/payload/reason").asText());
            assertEquals("seg-queued", findTextFrame(s, "turn_terminal").at("/payload/segmentId").asText());
            assertTrue(awaitReplyFor(s, "seg-hold").path("payload").toString().contains(SegmentPipeline.FALLBACK_TEXT));
        } finally { release.countDown(); }
    }

    @Test void terminalDisabledStillBoundsExecutorQueueAndKeepsProcessingFallback() throws Exception {
        var provider = new HeldTurn();
        try (var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                options().safetyTimeoutMs(300).build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(true));
            String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
            var st = h.handshake().connection(s);
            var release = new CompletableFuture<Void>();
            try {
                st.connExecutor.execute(release::join);
                h.handleMessage(s, new TextMessage(textRequest(sid, "r", "queued", "test")));
                var ref = st.turns.snapshot().processing();
                st.owners.get(ref).permit().revoked().get(3, TimeUnit.SECONDS);
                assertNull(st.turns.snapshot().processing());
                assertTrue(terminals(s, "queued").isEmpty());
            } finally {
                release.complete(null);
            }
            capture(h, s, sid, "hold");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertEquals(SegmentPipeline.FALLBACK_TEXT, awaitReplyFor(s, "seg-hold").at("/payload/text").asText());
            provider.pending.complete(new OnlineSpeechResult(Reply.ofText("late"), ""));
            st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(0, provider.textCalls.get());
            assertEquals(1, terminals(s, "seg-hold").size());
            assertNull(findTextFrame(s, "turn_terminal"));
        }
    }

    static TextMessage cancelSegment(String segment) {
        return new TextMessage("{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"" + segment + "\"}}");
    }

    static List<JsonNode> terminals(StubSession s, String segment) {
        synchronized (s.sent) {
            return s.sent.stream().filter(TextMessage.class::isInstance).map(VoiceGatewayHandlerTest::parse)
                    .filter(f -> segment.equals(f.at("/payload/segmentId").asText()))
                    .filter(f -> List.of("reply", "error", "turn_terminal", "audio_reply_end")
                            .contains(f.path("type").asText())).toList();
        }
    }

    @Test void terminalTextRaceAndThreeDistinctIds() throws Exception {
        for (int i = 0; i < 40; i++) {
            var provider = new HeldTurn() {
                @Override public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
                    started.countDown();
                    return pending;
                }
            };
            try (var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                    options().turnTerminalEnabled(true).build())) {
                var s = open(h);
                receiveAndDrain(h, s, terminalHello(true));
                String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
                var st = h.handshake().connection(s);
                h.handleMessage(s, new TextMessage(textRequest(sid, "r", "seg", "test")
                        .replace("\"utteranceId\":\"r\"", "\"utteranceId\":\"u\"")));
                assertTrue(provider.started.await(3, TimeUnit.SECONDS));
                Runnable success = () -> provider.pending.complete(new OnlineSpeechResult(Reply.ofText("ok"), ""));
                Runnable cancel = () -> h.handleMessage(s, cancelSegment("seg"));
                if (i == 0) {
                    cancel.run();
                    success.run();
                } else if (i == 1) {
                    success.run();
                    awaitReplyFor(s, "seg");
                    cancel.run();
                } else if (i == 2) {
                    h.afterConnectionClosed(s, CloseStatus.NORMAL);
                    success.run();
                    assertTrue(st.owners.isEmpty());
                    assertTrue(st.turns.snapshot().closed());
                    assertTrue(terminals(s, "seg").isEmpty());
                    continue;
                } else {
                    var race = CompletableFuture.runAsync(success);
                    cancel.run();
                    race.join();
                }
                st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
                var frames = terminals(s, "seg");
                assertEquals(1, frames.size());
                var terminal = frames.getFirst();
                assertEquals("r", terminal.at("/payload/requestId").asText());
                if (i == 0 || "turn_terminal".equals(terminal.path("type").asText())) {
                    assertEquals("u", terminal.at("/payload/utteranceId").asText());
                    assertEquals("CANCELLED", terminal.at("/payload/reason").asText());
                } else assertEquals("reply", terminal.path("type").asText());
                assertNull(st.turns.snapshot().processing());
            }
        }
    }

    @Test void terminalPairwiseSelectionBeforeAfterAndConcurrentWithClose() throws Exception {
        // Exercise the exact token directly so even a result/error already selected by
        // another worker can be delivered in either order, independent of model timing.
        try (var h = new VoiceGatewayHandler(new HeldTurn(), ttsOk(), noopOffline(), registry,
                options().turnTerminalEnabled(true).build())) {
            for (int first = 0; first < 6; first++) {
                for (int second = 0; second < 6; second++) {
                    if (first == second) continue;
                    for (boolean concurrent : new boolean[]{false, true}) {
                        var s = open(h);
                        receiveAndDrain(h, s, terminalHello(true));
                        String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
                        capture(h, s, sid, "pair");
                        var st = h.handshake().connection(s);
                        var token = st.owners.get(st.capture.ref).completion();
                        var downlink = h.handshake().downlink();
                        List<Runnable> exits = List.of(
                                () -> token.result(out -> out.sendReply(s,
                                        new SegmentPipeline.SegmentResult("ok", "ok", null, null),
                                        "seg-pair", null, st.ctx)),
                                () -> token.error(out -> out.sendError(s, st.ctx,
                                        "BUSY", "test", "seg-pair")),
                                token::discard,
                                () -> h.handleMessage(s, cancelSegment("seg-pair")),
                                () -> token.timeout().run(),
                                () -> h.afterConnectionClosed(s, CloseStatus.NORMAL));
                        if (concurrent) {
                            var gate = new java.util.concurrent.CyclicBarrier(2);
                            var a = exits.get(first);
                            var b = exits.get(second);
                            var race = CompletableFuture.runAsync(() -> {
                                try { gate.await(3, TimeUnit.SECONDS); }
                                catch (Exception failure) { throw new AssertionError(failure); }
                                a.run();
                            });
                            gate.await(3, TimeUnit.SECONDS);
                            b.run();
                            race.get(3, TimeUnit.SECONDS);
                        } else {
                            exits.get(first).run();
                            GatewayWriteOrderTest.awaitWrites(st.writer);
                            exits.get(second).run();
                        }
                        exits.get(0).run(); // late success
                        GatewayWriteOrderTest.awaitWrites(st.writer);
                        if (!st.closed) {
                            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                            while (token.receipt() == null && System.nanoTime() < until)
                                java.util.concurrent.locks.LockSupport.parkNanos(100_000);
                            assertEquals(OutboundFrame.Result.WRITTEN, token.receipt());
                        }
                        var frames = terminals(s, "seg-pair");
                        if (concurrent && (first == 5 || second == 5)) {
                            assertTrue(frames.size() <= 1);
                        } else {
                            assertEquals(first == 5 ? 0 : 1, frames.size());
                            if (!concurrent && first != 5) {
                                var frame = frames.getFirst();
                                assertEquals(List.of("reply", "error", "DISCARDED", "CANCELLED", "TIMED_OUT").get(first),
                                        frame.at("/payload/reason").asText(frame.path("type").asText()));
                            }
                        }
                        h.afterConnectionClosed(s, CloseStatus.NORMAL);
                        assertTrue(st.owners.isEmpty());
                    }
                }
            }
        }
    }

    @Test void terminalEarlyCommitEmptyPcmRejectionAndBrokenTransport() throws Exception {
        try (var h = new VoiceGatewayHandler(new HeldTurn(), ttsOk(), noopOffline(), registry,
                options().turnTerminalEnabled(true).build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(true));
            String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
            var st = h.handshake().connection(s);
            h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "empty", "u")));
            h.handleMessage(s, new TextMessage(turnCommit("empty", "u")));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            h.handleMessage(s, cancelSegment("empty"));
            GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
            assertEquals(1, terminals(s, "empty").size());
            assertEquals("DISCARDED", terminals(s, "empty").getFirst().at("/payload/reason").asText());
            assertNull(st.turns.snapshot().recording());
            st.connExecutor.shutdown();
            receiveAndDrain(h, s, new TextMessage(textRequest(sid, "r", "busy", "test")));
            assertEquals(1, terminals(s, "busy").size());
            assertEquals("BUSY", terminals(s, "busy").getFirst().at("/payload/code").asText());
            assertNull(st.turns.snapshot().processing());
            capture(h, s, sid, "broken");
            s.failWrite = true;
            h.handleMessage(s, cancelSegment("seg-broken"));
            // Writer failure retires the connection before asynchronous socket cleanup.
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while ((s.closeStatus == null || !st.owners.isEmpty()) && System.nanoTime() < until) Thread.sleep(1);
            assertNull(h.handshake().connection(s));
            assertNotNull(s.closeStatus);
            assertTrue(st.owners.isEmpty());
        }
    }

    @Test void terminalStreamHeadIsAbortedOnceButDeliveredTailIsFinal() throws Exception {
        for (boolean tail : new boolean[]{false, true}) {
            var provider = new HeldTurn() {
                @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx,
                        String uid, OnlineAudioSink audio, com.autovoice.server.contracts.OnlineAsrSink asr) {
                    asr.onResult("hello", true);
                    audio.onStart(16000, 1, "pcm_s16le");
                    if (tail) audio.onComplete("done", null);
                    return pending;
                }
            };
            try (var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry,
                    options().turnTerminalEnabled(true).build())) {
                var s = open(h);
                receiveAndDrain(h, s, terminalHello(true));
                String sid = parse(s.sent.get(0)).at("/payload/sessionId").asText();
                capture(h, s, sid, "hold");
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitType(s, tail ? "audio_reply_end" : "audio_reply_start");
                h.handleMessage(s, cancelSegment("seg-hold"));
                provider.pending.complete(new OnlineSpeechResult(Reply.ofText("late"), ""));
                h.handshake().connection(s).connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
                var frames = terminals(s, "seg-hold");
                assertEquals(1, frames.size());
                assertEquals(tail ? "audio_reply_end" : "turn_terminal", frames.getFirst().path("type").asText());
            }
        }
    }

    private static class HeldTurn implements OnlineSpeechProvider, OnlineTextProvider {
        final CountDownLatch started = new CountDownLatch(1);
        final CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>();
        final AtomicInteger cancels = new AtomicInteger();
        final AtomicInteger textCalls = new AtomicInteger();
        final AtomicReference<com.autovoice.server.contracts.OnlineAsrSink> sink = new AtomicReference<>();

        public String id() { return "turn-admission"; }
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid,
                OnlineAudioSink audio, com.autovoice.server.contracts.OnlineAsrSink asr) {
            if ("hold".equals(uid)) com.autovoice.server.businesscatalog.speech.OperationSink.bind(audio, cancels::incrementAndGet);
            return process(pcm, ctx, uid);
        }
        public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink out,
                                             com.autovoice.server.contracts.OnlineAsrSink asr) {
            sink.set(asr);
            return null;
        }
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
            if ("hold".equals(uid)) {
                started.countDown();
                return pending;
            }
            return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("audio"), ""));
        }
        public CompletableFuture<OnlineSpeechResult> processText(String text, SessionContext ctx, String uid) {
            textCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("text"), ""));
        }
        public void cancel(SessionContext ctx, String uid) {
            if ("hold".equals(uid)) cancels.incrementAndGet();
        }
    }

    static void capture(VoiceGatewayHandler h, StubSession s, String sid, String uid) {
        h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-" + uid, uid)));
        h.handleMessage(s, new BinaryMessage(new byte[]{1}));
    }

    @Test void earlyEvidenceReservesCaptureAndCancelsOnce() throws Exception {
        for (boolean asr : new boolean[]{true, false}) {
            var provider = new HeldTurn();
            var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry, options().build());
            try {
                var s = open(h);
                String sid = handshake(h, s);
                capture(h, s, sid, "hold");
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                assertTrue(provider.started.await(2, TimeUnit.SECONDS));
                capture(h, s, sid, "next");
                var sink = provider.sink.get();
                sink.onTurnEstablished();
                sink.onResult(" ", true);
                assertEquals(0, provider.cancels.get());
                if (asr) sink.onResult("next", true);
                else h.handleMessage(s, new TextMessage(turnCommit("seg-next", "next")));
                assertEquals(1, provider.cancels.get());
                h.handleMessage(s, new TextMessage(turnCommit("seg-next", "next")));
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitReplyFor(s, "seg-next");
                assertEquals(1, provider.cancels.get());
                assertFalse(provider.pending.isCancelled());
            } finally { h.close(); }
        }
    }

    @Test void fullQueueRejectsWithoutConsumingRequestOrRevokingProcessing() throws Exception {
        var provider = new HeldTurn();
        var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry, options().build());
        try {
            var s = open(h);
            String sid = handshake(h, s);
            capture(h, s, sid, "hold");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertTrue(provider.started.await(2, TimeUnit.SECONDS));
            capture(h, s, sid, "queued");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            var state = h.handshake().connection(s);
            var before = state.turns.snapshot();
            var text = new TextMessage(textRequest(sid, "request", "seg-text", "test")
                    .replace("\"utteranceId\":\"request\"", "\"utteranceId\":\"distinct\""));
            receiveAndDrain(h, s, text);
            assertEquals("BUSY", findFrame(s, "error").path("payload").path("code").asText());
            capture(h, s, sid, "full");
            h.handleMessage(s, new TextMessage(turnCommit("seg-full", "full")));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertEquals(0, provider.cancels.get());
            assertEquals(0, provider.textCalls.get());
            assertEquals(before, state.turns.snapshot());
            assertEquals(2, state.owners.size());
            h.handleMessage(s, new TextMessage("{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"seg-queued\"}}"));
            h.handleMessage(s, text);
            awaitReplyFor(s, "seg-text");
            assertEquals(1, provider.textCalls.get());
            assertEquals(1, provider.cancels.get());
        } finally { h.close(); }
    }

    @Test void oldCloseAndLateAsrDoNotCancelResumedCaptureWithSameIds() throws Exception {
        var provider = new HeldTurn();
        var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry, options().build());
        try {
            var old = open(h);
            String sid = handshake(h, old);
            capture(h, old, sid, "hold");
            var oldSink = provider.sink.get();
            var next = open(h);
            receiveAndDrain(h, next, new TextMessage(helloWithSessionId(sid)));
            capture(h, next, sid, "hold");
            h.handleMessage(next, new TextMessage(audioEnd(sid)));
            assertTrue(provider.started.await(2, TimeUnit.SECONDS));
            h.afterConnectionClosed(old, CloseStatus.NORMAL);
            oldSink.onResult("late", true);
            assertNull(findTextFrame(next, "asr_partial"));
            assertEquals(0, provider.cancels.get());
            provider.pending.complete(new OnlineSpeechResult(Reply.ofText("active"), ""));
            awaitReplyFor(next, "seg-hold");
        } finally { h.close(); }
    }

    @Test void invalidAndEmptyCaptureAndRejectedWorkerReleaseOnlyTheirOwnSlot() throws Exception {
        var provider = new HeldTurn();
        var h = new VoiceGatewayHandler(provider, ttsOk(), noopOffline(), registry, options().build());
        try {
            var s = open(h);
            String sid = handshake(h, s);
            var st = h.handshake().connection(s);
            capture(h, s, "wrong", "wrong");
            GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
            assertEquals("BAD_SESSION", findFrame(s, "error").path("payload").path("code").asText());
            h.handleMessage(s, new TextMessage(audioStart(sid, "bad").replace("16000", "8000")));
            assertEquals(0, st.turns.snapshot().lastOrder());
            h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "empty")));
            var empty = st.capture.ref;
            h.handleMessage(s, new TextMessage(turnCommit("unknown", "empty")));
            assertEquals(0, st.turns.snapshot().highWater());
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertNull(st.turns.snapshot().recording());
            assertFalse(st.owners.get(empty).permit().allowsOutput());
            st.connExecutor.shutdown();
            capture(h, s, sid, "rejected");
            var rejected = st.capture.ref;
            receiveAndDrain(h, s, new TextMessage(audioEnd(sid)));
            assertNull(st.turns.snapshot().processing());
            assertFalse(st.owners.get(rejected).permit().allowsOutput());
            assertEquals("BUSY", parse(s.sent.getLast()).at("/payload/code").asText());
        } finally { h.close(); }
    }

    // ---------- helpers ----------

    private VoiceGatewayHandler newHandler(AsrProvider asr, LlmProvider llm, TtsProvider tts) {
        return newHandler(asr, llm, tts, noopOffline());
    }

    private VoiceGatewayHandler newHandler(AsrProvider asr, LlmProvider llm, TtsProvider tts,
                                           TurnRecognizer offline) {
        return new VoiceGatewayHandler(new ClassicOnlineSpeechProvider(asr, llm), tts, offline,
                registry, options().build());
    }

    /** 鉴权开启（M1）的 handler：设备表 + 连接上限可配。 */
    private VoiceGatewayHandler newAuthHandler(Map<String, String> devices, int maxConnections) {
        return new VoiceGatewayHandler(new ClassicOnlineSpeechProvider(asr("x"), llm("LLM")),
                ttsOk(), noopOffline(), registry,
                options().nluGraceMs(1500).authEnabled(true).authDevices(devices)
                .maxConnections(maxConnections).build());
    }

    /** 带设备凭据的 hello（鉴权开启时的合法握手）。 */
    private static String helloWithAuth(String deviceId, String authToken) {
        return "{\"type\":\"hello\",\"payload\":{\"client\":\"autovoice-android\",\"protocolVersion\":\"1.1\",\"deviceId\":\""
                + deviceId + "\",\"authToken\":\"" + authToken + "\"}}";
    }

    static void receiveAndDrain(VoiceGatewayHandler handler, StubSession socket, WebSocketMessage<?> message) {
        var st = handler.handshake().connection(socket);
        handler.handleMessage(socket, message);
        if (st == null) return;
        GatewayWriteOrderTest.awaitWrites(st.writer);
        if (st.rejecting) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (socket.closeStatus == null && System.nanoTime() < until)
                java.util.concurrent.locks.LockSupport.parkNanos(100_000);
            assertNotNull(socket.closeStatus);
        }
    }

    static StubSession open(VoiceGatewayHandler h) {
        StubSession s = new StubSession();
        h.afterConnectionEstablished(s);
        return s;
    }

    /** hello → 返回服务端采纳的 sessionId。 */
    private static String handshake(VoiceGatewayHandler h, StubSession s) {
        receiveAndDrain(h, s, new TextMessage(hello()));
        return parse(s.sent.get(0)).get("payload").get("sessionId").asText();
    }

    private static AsrProvider asr(String text) {
        return (pcm, ctx) -> text;
    }

    private static LlmProvider llm(String text) {
        return (t, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text));
    }

    private static OnlineSpeechProvider online(Reply reply) {
        return new OnlineSpeechProvider() {
            @Override
            public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm16k, com.autovoice.server.contracts.SessionContext context,
                    String utteranceId) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(reply, ""));
            }

            @Override
            public String id() {
                return "test-s2s";
            }
        };
    }

    /** LLM 慢响应（B5 pending 竞态用例用）：delayMs 后才返回文本回复，模拟工具循环推理耗时。 */
    private static LlmProvider slowLlm(long delayMs, String text) {
        return (t, ctx) -> CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Reply.ofText(text);
        });
    }

    /** LLM function calling 产出 action 回复（speakText 由服务端模板生成）。 */
    private static LlmProvider llmAction() {
        return (t, ctx) -> CompletableFuture.completedFuture(Reply.ofAction(
                Intent.of("1.0", "climate", "set_temperature", Map.of(), 0.95, "llm.car_control", null),
                "已为您执行空调指令"));
    }

    private static TtsProvider ttsOk() {
        return (text, ctx) -> Reply.ofAudio("audio/wav", WAV);
    }

    /** 直接复用共享 fixture（shared/fixtures/gateway-hello.json，sessionId=demo-1），禁止复制粘贴。 */
    private static String hello() {
        return TestFixtures.HELLO_JSON;
    }

    static String helloWithSessionId(String sessionId) {
        return "{\"type\":\"hello\",\"payload\":{\"client\":\"autovoice-android\","
                + "\"protocolVersion\":\"1.1\",\"sessionId\":\"" + sessionId + "\"}}";
    }

    /** D02a：带设备凭据 + 会话恢复字段的 hello。 */
    private static String helloWithRecovery(String deviceId, String authToken,
                                            String sessionId, String resumeToken) {
        String token = resumeToken == null ? "" : resumeToken;
        return "{\"type\":\"hello\",\"payload\":{\"client\":\"autovoice-android\","
                + "\"protocolVersion\":\"1.1\",\"deviceId\":\"" + deviceId + "\","
                + "\"authToken\":\"" + authToken + "\",\"sessionId\":\"" + sessionId + "\","
                + "\"resumeToken\":\"" + token + "\"}}";
    }

    private static String audioStart(String sessionId) {
        return audioStart(sessionId, null);
    }

    /** segmentId（可选，protocol.md §3.2）：客户端每轮话语生成的唯一 ID，非空时随 audio_start 发送。 */
    private static String audioStart(String sessionId, String segmentId) {
        String seg = segmentId == null ? "" : ",\"segmentId\":\"" + segmentId + "\"";
        return "{\"type\":\"audio_start\",\"payload\":{\"sessionId\":\"" + sessionId
                + "\",\"sampleRate\":16000,\"channels\":1,\"encoding\":\"pcm_s16le\"" + seg + "}}";
    }

    /** audio_start 携带端侧 utteranceId（可选，telemetry 贯通）：服务端原样采纳进决策事件。 */
    private static String audioStartWithUtteranceId(String sessionId, String utteranceId) {
        return "{\"type\":\"audio_start\",\"payload\":{\"sessionId\":\"" + sessionId
                + "\",\"sampleRate\":16000,\"channels\":1,\"encoding\":\"pcm_s16le\""
                + ",\"utteranceId\":\"" + utteranceId + "\"}}";
    }


    static String audioStartWithUtteranceId(String sessionId, String segmentId, String utteranceId) {
        return "{\"type\":\"audio_start\",\"payload\":{\"sessionId\":\"" + sessionId
                + "\",\"sampleRate\":16000,\"channels\":1,\"encoding\":\"pcm_s16le\""
                + ",\"segmentId\":\"" + segmentId + "\",\"utteranceId\":\"" + utteranceId + "\"}}";
    }

    static String audioEnd(String sessionId) {
        return "{\"type\":\"audio_end\",\"payload\":{\"sessionId\":\"" + sessionId + "\",\"durationMs\":640}}";
    }

    static String turnCommit(String segmentId, String utteranceId) {
        return "{\"type\":\"turn_commit\",\"payload\":{\"segmentId\":\"" + segmentId
                + "\",\"utteranceId\":\"" + utteranceId + "\"}}";
    }

    /** tts_request（segmentId 可选，protocol.md §4.5）：text 必填。 */
    private static String ttsRequest(String text, String segmentId) {
        String seg = segmentId == null ? "" : ",\"segmentId\":\"" + segmentId + "\"";
        return "{\"type\":\"tts_request\",\"payload\":{\"text\":\"" + text + "\"" + seg + "}}";
    }

    static JsonNode parse(WebSocketMessage<?> m) {
        try {
            return MAPPER.readTree(((TextMessage) m).getPayload());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** 等待工作线程（M2 异步化）把消息补齐再断言。 */
    private static void awaitSent(StubSession s, int n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && s.sent.size() < n) {
            Thread.sleep(20);
        }
        assertEquals(n, s.sent.size(), "5s 内应收到 " + n + " 条下行消息（异步处理）");
    }

    static JsonNode awaitType(StubSession s, String type) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        JsonNode frame;
        while (System.currentTimeMillis() < deadline) {
            frame = findTextFrame(s, type);
            if (frame != null) return frame;
            Thread.sleep(20);
        }
        throw new AssertionError("5s 内未收到 " + type);
    }

    private static JsonNode findTextFrame(StubSession s, String type) {
        synchronized (s.sent) {
            for (WebSocketMessage<?> message : s.sent) {
                if (!(message instanceof TextMessage)) continue;
                JsonNode frame = parse(message);
                if (type.equals(frame.path("type").asText())) return frame;
            }
        }
        return null;
    }

    /** 等待携带指定 segmentId 的 reply 帧（撤销用例不依赖消息总数，容忍前置 pending）。 */
    static JsonNode awaitReplyFor(StubSession s, String segmentId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            synchronized (s.sent) {
                for (WebSocketMessage<?> message : s.sent) {
                    JsonNode reply = parse(message);
                    if ("reply".equals(reply.path("type").asText())
                            && segmentId.equals(reply.path("payload").path("segmentId").asText())) {
                        return reply;
                    }
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("5s 内未收到 segmentId=" + segmentId + " 的 reply");
    }

    /** 按类型查找第一条帧（线程安全快照遍历），无则返回 null。 */
    private static JsonNode findFrame(StubSession s, String type) {
        synchronized (s.sent) {
            for (WebSocketMessage<?> m : s.sent) {
                JsonNode n = parse(m);
                if (type.equals(n.get("type").asText())) {
                    return n;
                }
            }
        }
        return null;
    }

    /**
     * 输出撤销用例通用断言：无 error 帧；被拦截段至多出现撤销前已下发的
     * pending 占位（offline 空结果 + LLM 未完成的前置竞态），其余下行一律拦截。
     */
    private static void assertNoErrorAndOnlyPreRevocationPendingFor(StubSession s, String segmentId) {
        synchronized (s.sent) {
            for (WebSocketMessage<?> m : s.sent) {
                JsonNode n = parse(m);
                assertFalse("error".equals(n.get("type").asText()),
                        "输出撤销后不得出现 BUSY 等 error 帧: " + n);
                JsonNode p = n.get("payload");
                if (p != null && p.has("segmentId") && segmentId.equals(p.get("segmentId").asText())) {
                    assertEquals("pending", n.get("type").asText(),
                            "被拦截段仅允许撤销前已下发的 pending 占位: " + n);
                }
            }
        }
    }

    /** 最小 WebSocketSession stub：记录所有下行消息与最近一次服务端关闭（closeStatus）。
     *  下行可能来自工作线程（M2 异步化），sent 必须线程安全。 */
    static final class StubSession implements WebSocketSession {
        final List<WebSocketMessage<?>> sent = Collections.synchronizedList(new ArrayList<>());
        volatile CloseStatus closeStatus;

        @Override public String getId() { return "ws-1"; }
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
        volatile Runnable beforeReply;
        volatile Runnable duringReady;
        boolean failWrite;
        @Override public void sendMessage(WebSocketMessage<?> message) throws IOException {
            if (beforeReply != null && message instanceof TextMessage text
                    && text.getPayload().contains("\"type\":\"reply\"")) beforeReply.run();
            if (duringReady != null && message instanceof TextMessage text
                    && text.getPayload().contains("\"type\":\"chat_ready\"")) duringReady.run();
            if (failWrite) throw new IOException("injected transport failure");
            sent.add(message);
        }
        @Override public void close() throws IOException { close(CloseStatus.NORMAL); }
        @Override public void close(CloseStatus status) throws IOException { this.closeStatus = status; }
    }
}
