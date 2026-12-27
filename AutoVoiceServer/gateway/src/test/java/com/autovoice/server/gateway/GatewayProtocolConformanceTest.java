package com.autovoice.server.gateway;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AC-TEST-2 protocol conformance recorder.
 *
 * <p>Drives the real {@link VoiceGatewayHandler} handling chain in-process and records the
 * JSON frames that the handler actually emits. This is intentionally <em>not</em> a Spring Boot
 * server test: there is no servlet container, WebSocket transport, Spring bean wiring, or real
 * ASR/LLM/TTS provider. The Node validator consumes these recordings to check them against the
 * shared protocol schema and semantic expectations.</p>
 *
 * <p>Only transport-irrelevant nondeterministic values are normalised before writing:
 * the server-generated sessionId and resumeToken, wall-clock timestamps, and the compatibility
 * actionId UUID. Every other field is exactly what {@code GatewayDownlink} serialised.</p>
 */
class GatewayProtocolConformanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long FIXED_CLOCK = 1_700_000_000_000L;
    private static final String FIXED_SESSION = "session-1";
    private static final String FIXED_RESUME_TOKEN = "0".repeat(64);
    private static final byte[] WAV = {0x52, 0x49, 0x46, 0x46};

    private static final Path RECORD_DIR = Path.of(System.getProperty(
            "autovoice.protocol.recordDir", "build/protocol-recordings"));

    @Test
    void recordsHandlerDownlinkFramesForProtocolScenarios() throws Exception {
        Files.createDirectories(RECORD_DIR);
        recordHelloReady();
        recordTextRequest();
        recordRetry(false);
        recordRetry(true);
        recordAudioStartEnd();
        recordTravelStart();
        recordNewsStart();
        recordCancelTurn("cancel-turn", false, false);
        recordCancelTurn("terminal-voice-cancelled", true, true);
        recordCancelTurn("terminal-unnegotiated", true, false);
        recordSupersededText();
        recordNavigationProposal();
        recordUnsupportedTextError();
    }

    // ---------- scenarios ----------

    private void recordHelloReady() throws Exception {
        try (var handler = new VoiceGatewayHandler(classic("hello", "hello reply"), ttsOk(),
                NluService.NONE, new SessionRegistry(), options().build())) {
            StubSession s = open(handler);
            handler.handleMessage(s, new TextMessage(TestFixtures.HELLO_JSON));
            awaitType(s, "ready");
            emit("hello-ready", s);
        }
    }

    private void recordTextRequest() throws Exception {
        LlmProvider textReply = (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("text reply ok"));
        try (var handler = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider((pcm, ctx) -> {
                    throw new AssertionError("text scenario must not enter audio ASR");
                }, textReply), ttsOk(), NluService.NONE, new SessionRegistry(), options().build())) {
            StubSession s = open(handler);
            String sid = handshake(handler, s);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", sid);
            payload.put("requestId", "req-text-1");
            payload.put("utteranceId", "utt-text-1");
            payload.put("segmentId", "seg-text-1");
            payload.put("text", "hello from text");
            payload.put("language", "zh-CN");
            payload.put("inputSource", "text");
            payload.put("contextVersion", 1);
            payload.put("context", Map.of());
            handler.handleMessage(s, new TextMessage(frame("text_request", payload)));
            awaitReplyFor(s, "seg-text-1");
            emit("text-request", s);
        }
    }

    private void recordRetry(boolean text) throws Exception {
        var started = new CountDownLatch(1);
        var held = new CompletableFuture<Reply>();
        LlmProvider llm = (input, ctx) -> {
            started.countDown();
            return held;
        };
        try (var handler = new VoiceGatewayHandler(new ClassicOnlineSpeechProvider((pcm, ctx) -> "speech", llm),
                ttsOk(), NluService.NONE, new SessionRegistry(), options().build())) {
            var s = open(handler);
            var sid = handshake(handler, s);
            var start = new TextMessage(text ? VoiceGatewayHandlerTest.textRequest(sid, "retry", "original", "hello")
                    : audioStart(sid, "original", "retry"));
            handler.handleMessage(s, start);
            if (!text) {
                handler.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
                handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            awaitType(s, "pending");
            handler.handleMessage(s, start);
            if (text) handler.handleMessage(s, new TextMessage(
                    VoiceGatewayHandlerTest.textRequest(sid, "retry", "other", "hello")));
            held.complete(Reply.ofText("once"));
            awaitReplyFor(s, "original");
            handler.handleMessage(s, start);
            GatewayWriteOrderTest.awaitWrites(handler.handshake().connection(s).writer);
            emit(text ? "retry-text" : "retry-voice", s);
        }
    }

    private void recordAudioStartEnd() throws Exception {
        Intent intent = Intent.of("1.0", "climate", "set_temperature", Map.of(), 0.95,
                "llm.deepseek", null);
        LlmProvider action = (text, ctx) -> CompletableFuture.completedFuture(
                Reply.ofAction(intent, "Setting temperature to 24"));
        try (var handler = new VoiceGatewayHandler(
                new ClassicOnlineSpeechProvider((pcm, ctx) -> "set temperature to 24", action),
                ttsOk(), NluService.NONE, new SessionRegistry(), options().build())) {
            StubSession s = open(handler);
            String sid = handshake(handler, s);
            handler.handleMessage(s, new TextMessage(audioStart(sid, "seg-audio-1", "utt-audio-1")));
            handler.handleMessage(s, new BinaryMessage(new byte[]{1, 2, 3, 4}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            awaitReplyFor(s, "seg-audio-1");
            emit("audio-start-end", s);
        }
    }

    private void recordTravelStart() throws Exception {
        travelTurn(Map.of("city", SlotValue.stringValue("杭州"), "days", SlotValue.number(2)), true);
    }

    @Test void invalidTravelNeverIssuesAnActionOrDocumentPermit() throws Exception {
        var city = SlotValue.stringValue("杭州");
        travelTurn(Map.of("city", city), false);
        for (var days : List.of(SlotValue.number(1.5), SlotValue.number(4), SlotValue.stringValue("2"))) {
            travelTurn(Map.of("city", city, "days", days), false);
        }
    }

    private void travelTurn(Map<String, SlotValue> slots, boolean valid) throws Exception {
        AtomicReference<OnlineAudioSink> documentSink = new AtomicReference<>();
        AtomicInteger admitted = new AtomicInteger();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "protocol-travel"; }

            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("travel scenario expects the streaming entry point");
            }

            @Override public OnlineSpeechStream openStream(SessionContext ctx, String uid,
                                                            OnlineAudioSink sink, OnlineAsrSink asrSink) {
                documentSink.set(sink);
                return new OnlineSpeechStream() {
                    @Override public void append(byte[] pcm) { }

                    @Override public CompletableFuture<OnlineSpeechResult> finish() {
                        Intent intent = Intent.of("1.0", "travel", "plan_guide", slots, 1.0,
                                "llm.plan_travel", null);
                        return CompletableFuture.completedFuture(new OnlineSpeechResult(
                                Reply.ofAction(intent, "Generating your travel guide"), "plan a trip"));
                    }

                    @Override public void cancel() { }
                };
            }

            @Override public void admitTravel(SessionContext ctx, String uid) {
                admitted.incrementAndGet();
                OnlineAudioSink sink = documentSink.get();
                sink.onDocument("start", "");
                sink.onDocument("delta", "# Hangzhou guide");
                sink.onDocument("complete", "");
            }
        };
        try (var handler = new VoiceGatewayHandler(provider, ttsOk(), NluService.NONE,
                new SessionRegistry(), options().build())) {
            StubSession s = open(handler);
            String sid = handshake(handler, s);
            handler.handleMessage(s, new TextMessage(audioStart(sid, "seg-travel-1", "utt-travel-1")));
            handler.handleMessage(s, new BinaryMessage(new byte[]{5}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            var reply = awaitReplyFor(s, "seg-travel-1");
            assertTrue(admitted.get() == 0, "travel generation must wait for travel_start");
            handler.handleMessage(s, new TextMessage(frame("travel_start",
                    Map.of("segmentId", "seg-travel-1", "utteranceId", "utt-travel-1"))));
            if (!valid) {
                assertTrue(reply.at("/payload/intent").isMissingNode());
                assertTrue(reply.at("/payload/actionId").isMissingNode());
                assertTrue("text".equals(reply.at("/payload/kind").asText()));
                assertTrue(admitted.get() == 0, "invalid travel must not be admitted");
                assertTrue(firstType(s, "document_stream") == null);
                return;
            }
            awaitFrame(s, "travel document complete",
                    f -> "document_stream".equals(f.path("type").asText())
                            && "complete".equals(f.at("/payload/operation").asText()));
            assertTrue(admitted.get() >= 1, "travel_start must reach the real admission hook");
            emit("travel-start", s);
        }
    }

    private void recordNewsStart() throws Exception {
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "protocol-news"; }

            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                NewsSlot slot = (NewsSlot) ctx.attrs().get(NewsSlot.KEY);
                if (slot == null) {
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(
                            Reply.ofText("news unavailable"), "news"));
                }
                slot.prepare(out -> out.accept("**Hangzhou** news"), () -> { });
                Intent intent = Intent.of("1.0", "news", "read_briefing", Map.of(), 1.0,
                        "llm.news", null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAction(intent, "Preparing news"), "news briefing"));
            }
        };
        try (var handler = new VoiceGatewayHandler(provider, ttsOk(), NluService.NONE,
                new SessionRegistry(), options().newsEnabled(true).build())) {
            StubSession s = open(handler);
            String sid = handshakeWithCapabilities(handler, s, "1.1",
                    List.of("markdown_reply", "news_stream_v1"));
            JsonNode ready = firstType(s, "ready");
            assertNotNull(ready, "ready frame required for news negotiation");
            assertTrue(ready.at("/payload/capabilities").toString().contains("news_stream_v1"),
                    "news_stream_v1 must be negotiated for this scenario");
            handler.handleMessage(s, new TextMessage(audioStart(sid, "seg-news-1", "utt-news-1")));
            handler.handleMessage(s, new BinaryMessage(new byte[]{6}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            awaitReplyFor(s, "seg-news-1");
            handler.handleMessage(s, new TextMessage(frame("news_start",
                    Map.of("segmentId", "seg-news-1", "utteranceId", "utt-news-1"))));
            awaitFrame(s, "news stream complete",
                    f -> "news_stream".equals(f.path("type").asText())
                            && "complete".equals(f.at("/payload/operation").asText()));
            emit("news-start", s);
        }
    }

    private void recordSupersededText() throws Exception {
        var started = new CountDownLatch(1);
        var held = new CompletableFuture<Reply>();
        LlmProvider llm = (text, ctx) -> {
            if ("first".equals(text)) {
                started.countDown();
                return held;
            }
            return CompletableFuture.completedFuture(Reply.ofText("next reply"));
        };
        try (var handler = new VoiceGatewayHandler(new ClassicOnlineSpeechProvider((pcm, ctx) -> "", llm),
                ttsOk(), NluService.NONE, new SessionRegistry(), options().turnTerminalEnabled(true).build())) {
            StubSession s = open(handler);
            String sid = handshakeWithCapabilities(handler, s, "1.1", List.of("turn_terminal_v1"));
            for (String id : List.of("first", "next")) {
                handler.handleMessage(s, new TextMessage(frame("text_request", Map.of(
                        "sessionId", sid, "requestId", "req-" + id, "segmentId", "seg-" + id,
                        "utteranceId", "utt-" + id, "text", id, "language", "zh-CN",
                        "inputSource", "text", "contextVersion", 1, "context", Map.of()))));
                if ("first".equals(id)) {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    awaitType(s, "pending");
                }
            }
            awaitReplyFor(s, "seg-next");
            held.complete(Reply.ofText("late"));
            emit("terminal-text-superseded", s);
        }
    }

    private void recordCancelTurn(String scenario, boolean enabled, boolean offer) throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>();
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "protocol-cancel"; }

            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                if (calls.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    return pending;
                }
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofText("second turn reply"), "second asr"));
            }
        };
        try (var handler = new VoiceGatewayHandler(provider, ttsOk(), NluService.NONE,
                new SessionRegistry(), options().turnTerminalEnabled(enabled).build())) {
            StubSession s = open(handler);
            String sid = offer ? handshakeWithCapabilities(handler, s, "1.1", List.of("turn_terminal_v1"))
                    : handshake(handler, s);
            handler.handleMessage(s, new TextMessage(audioStart(sid, "seg-cancel-old", "utt-cancel-old")));
            handler.handleMessage(s, new BinaryMessage(new byte[]{7}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "first turn never reached provider");

            handler.handleMessage(s, new TextMessage(frame("cancel_turn",
                    Map.of("segmentId", "seg-cancel-old", "reason", "local_won"))));
            handler.handleMessage(s, new TextMessage(audioStart(sid, "seg-after-cancel", "utt-after-cancel")));
            handler.handleMessage(s, new BinaryMessage(new byte[]{8}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            awaitReplyFor(s, "seg-after-cancel");

            // The in-flight provider future was intentionally not cancelled. Let it finish late;
            // the revoked output permit must keep all of its frames off the wire.
            pending.complete(new OnlineSpeechResult(Reply.ofText("LATE_REPLY_MUST_NOT_LEAK"), "late asr"));
            Thread.sleep(300);
            emit(scenario, s);
        }
    }

    private void recordNavigationProposal() throws Exception {
        NavigationTurns turns = new NavigationTurns() {
            @Override public boolean available() { return true; }

            @Override public CompletableFuture<Reply> complete(
                    SessionContext context, String text, String utteranceId, LlmProvider model) {
                NavigationTurns.Input input = (NavigationTurns.Input) context.attrs().get(NavigationTurns.INPUT);
                List<Map<String, Object>> stops = List.of(
                        Map.of("stopId", "stop-1", "candidates", List.of(Map.of(
                                "id", "candidate-1",
                                "name", "West Lake",
                                "point", Map.of("crs", "GCJ02", "lat", 30.25, "lon", 120.15),
                                "evidenceRef", "evidence-1"))),
                        Map.of("stopId", "stop-2", "missing", "museum"));
                return CompletableFuture.completedFuture(Reply.ofNavigation(new Reply.NavigationProposal(
                        input.turnId(), input.base(), "RESOLVED", "NAVIGATE", List.of(),
                        List.of("AVOID_HIGHWAYS"), "query-1", stops)));
            }

            @Override public CompletableFuture<Map<String, Object>> query(
                    Connection connection, Map<String, Object> request) {
                return CompletableFuture.completedFuture(Map.of("status", "UNAVAILABLE"));
            }
        };
        var online = new ClassicOnlineSpeechProvider((pcm, ctx) -> "navigate to west lake",
                (text, ctx) -> {
                    throw new AssertionError("navigation proposal must not call the legacy model");
                });
        try (var handler = new VoiceGatewayHandler(online, ttsOk(), NluService.NONE,
                new SessionRegistry(), options().navigationTurns(turns).build())) {
            StubSession s = open(handler);
            String sid = handshakeWithCapabilities(handler, s, "1.2",
                    List.of("navigation_proposal_v1"));
            JsonNode ready = firstType(s, "ready");
            assertNotNull(ready, "ready frame required for navigation negotiation");
            assertTrue(ready.at("/payload/capabilities").toString().contains("navigation_proposal_v1"),
                    "navigation_proposal_v1 must be negotiated for this scenario");

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", sid);
            payload.put("sampleRate", 16000);
            payload.put("channels", 1);
            payload.put("encoding", "pcm_s16le");
            payload.put("segmentId", "seg-navigation-1");
            payload.put("utteranceId", "utt-navigation-1");
            payload.put("navigationContext", Map.of("turnId", "turn-navigation-1"));
            ObjectNode audio = (ObjectNode) MAPPER.valueToTree(payload);
            ((ObjectNode) audio.get("navigationContext")).putNull("base");
            handler.handleMessage(s, new TextMessage(frame("audio_start", audio)));
            handler.handleMessage(s, new BinaryMessage(new byte[]{9}));
            handler.handleMessage(s, new TextMessage(audioEnd(sid)));
            awaitFrame(s, "navigation proposal reply", f -> {
                if (!"reply".equals(f.path("type").asText())) return false;
                return "navigation".equals(f.at("/payload/kind").asText())
                        && "turn-navigation-1".equals(f.at("/payload/navigationProposal/turnId").asText());
            });
            emit("navigation-proposal", s);
        }
    }

    private void recordUnsupportedTextError() throws Exception {
        OnlineSpeechProvider provider = new OnlineSpeechProvider() {
            @Override public String id() { return "protocol-audio-only"; }

            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofText("audio reply"), "audio asr"));
            }
        };
        try (var handler = new VoiceGatewayHandler(provider, ttsOk(), NluService.NONE,
                new SessionRegistry(), options().build())) {
            StubSession s = open(handler);
            String sid = handshake(handler, s);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("sessionId", sid);
            payload.put("requestId", "req-error-text-1");
            payload.put("utteranceId", "utt-error-text-1");
            payload.put("segmentId", "seg-error-text-1");
            payload.put("text", "text without capability");
            payload.put("language", "zh-CN");
            payload.put("inputSource", "text");
            payload.put("contextVersion", 1);
            payload.put("context", Map.of());
            handler.handleMessage(s, new TextMessage(frame("text_request", payload)));
            JsonNode error = awaitType(s, "error");
            assertTrue("UNSUPPORTED_CAPABILITY".equals(error.at("/payload/code").asText()),
                    "audio-only provider must reject text with UNSUPPORTED_CAPABILITY");
            emit("error-unsupported-text", s);
        }
    }

    // ---------- recording / normalisation ----------

    private static void emit(String scenario, StubSession s) throws Exception {
        List<JsonNode> raw = new ArrayList<>();
        synchronized (s.sent) {
            for (WebSocketMessage<?> message : s.sent) {
                if (message instanceof TextMessage text) raw.add(MAPPER.readTree(text.getPayload()));
                else throw new AssertionError("unexpected non-text downlink frame in protocol transcript");
            }
        }
        String sessionId = null;
        String resumeToken = null;
        for (JsonNode frame : raw) {
            if ("ready".equals(frame.path("type").asText())) {
                sessionId = frame.at("/payload/sessionId").asText(null);
                resumeToken = frame.at("/payload/resumeToken").asText(null);
                break;
            }
        }
        assertNotNull(sessionId, "every scenario needs a ready frame");
        AtomicInteger actionIds = new AtomicInteger();
        ArrayNode frames = MAPPER.createArrayNode();
        for (JsonNode frame : raw) frames.add(normalize(frame, sessionId, resumeToken, actionIds));

        ObjectNode document = MAPPER.createObjectNode();
        document.put("scenario", scenario);
        document.put("handler", "com.autovoice.server.gateway.VoiceGatewayHandler");
        document.put("harness",
                "AutoVoiceServer/gateway GatewayProtocolConformanceTest (in-process handler; not Spring Boot)");
        document.set("frames", frames);

        Files.createDirectories(RECORD_DIR);
        Files.writeString(RECORD_DIR.resolve(scenario + ".json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Replace only fields whose values are inherently nondeterministic; the shape and every
     * protocol semantic value stays as the handler sent it.
     */
    private static JsonNode normalize(JsonNode node, String sessionId, String resumeToken,
                                      AtomicInteger actionIds) {
        if (node.isObject()) {
            ObjectNode out = MAPPER.createObjectNode();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            // Map.of iteration order is salted per JVM run; canonical key order keeps the
            // checked-in golden transcripts byte-for-byte reproducible.
            Collections.sort(names);
            for (String key : names) {
                JsonNode value = node.get(key);
                if (("serverTime".equals(key) || "timestampMs".equals(key)) && value.isNumber()) {
                    out.put(key, FIXED_CLOCK);
                } else if ("actionId".equals(key) && value.isTextual()) {
                    out.put(key, "action-" + actionIds.incrementAndGet());
                } else {
                    out.set(key, normalize(value, sessionId, resumeToken, actionIds));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            for (JsonNode child : node) out.add(normalize(child, sessionId, resumeToken, actionIds));
            return out;
        }
        if (node.isTextual()) {
            String text = node.asText();
            if (resumeToken != null && !resumeToken.isBlank() && resumeToken.equals(text)) {
                return MAPPER.getNodeFactory().textNode(FIXED_RESUME_TOKEN);
            }
            if (sessionId != null && !sessionId.isBlank() && text.contains(sessionId)) {
                return MAPPER.getNodeFactory().textNode(text.replace(sessionId, FIXED_SESSION));
            }
            return MAPPER.getNodeFactory().textNode(text);
        }
        return node.deepCopy();
    }

    // ---------- handler / provider helpers ----------

    private static GatewayOptions.Builder options() {
        return GatewayOptions.builder().safetyTimeoutMs(1_000).asrFailWaitMs(100).newsEnabled(false);
    }

    private static ClassicOnlineSpeechProvider classic(String asrText, String llmText) {
        LlmProvider llm = (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(llmText));
        return new ClassicOnlineSpeechProvider((pcm, ctx) -> asrText, llm);
    }

    private static TtsProvider ttsOk() {
        return (text, ctx) -> Reply.ofAudio("audio/wav", WAV);
    }

    private static StubSession open(VoiceGatewayHandler handler) {
        StubSession session = new StubSession();
        handler.afterConnectionEstablished(session);
        return session;
    }

    private static String handshake(VoiceGatewayHandler handler, StubSession session) throws Exception {
        handler.handleMessage(session, new TextMessage(TestFixtures.HELLO_JSON));
        return awaitType(session, "ready").at("/payload/sessionId").asText();
    }

    private static String handshakeWithCapabilities(VoiceGatewayHandler handler, StubSession session,
                                                    String version, List<String> capabilities) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("client", "autovoice-conformance");
        payload.put("protocolVersion", version);
        payload.put("capabilities", capabilities);
        handler.handleMessage(session, new TextMessage(frame("hello", payload)));
        return awaitType(session, "ready").at("/payload/sessionId").asText();
    }

    private static String frame(String type, Object payload) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", type);
        envelope.put("payload", payload);
        return MAPPER.writeValueAsString(envelope);
    }

    private static String audioStart(String sessionId, String segmentId, String utteranceId) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sessionId);
        payload.put("sampleRate", 16000);
        payload.put("channels", 1);
        payload.put("encoding", "pcm_s16le");
        payload.put("segmentId", segmentId);
        payload.put("utteranceId", utteranceId);
        return frame("audio_start", payload);
    }

    private static String audioEnd(String sessionId) throws Exception {
        return frame("audio_end", Map.of("sessionId", sessionId, "durationMs", 640));
    }

    // ---------- frame polling helpers ----------

    private static JsonNode awaitType(StubSession s, String type) throws InterruptedException {
        return awaitFrame(s, type, f -> type.equals(f.path("type").asText()));
    }

    private static JsonNode awaitReplyFor(StubSession s, String segmentId) throws InterruptedException {
        return awaitFrame(s, "reply for " + segmentId, f ->
                "reply".equals(f.path("type").asText())
                        && segmentId.equals(f.at("/payload/segmentId").asText()));
    }

    private static JsonNode awaitFrame(StubSession s, String label, Predicate<JsonNode> predicate)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JsonNode found = firstFrame(s, predicate);
            if (found != null) return found;
            Thread.sleep(10);
        }
        throw new AssertionError("timed out waiting for " + label + "; sent=" + snapshot(s));
    }

    private static JsonNode firstType(StubSession s, String type) {
        return firstFrame(s, f -> type.equals(f.path("type").asText()));
    }

    private static JsonNode firstFrame(StubSession s, Predicate<JsonNode> predicate) {
        synchronized (s.sent) {
            for (WebSocketMessage<?> message : s.sent) {
                if (!(message instanceof TextMessage text)) continue;
                try {
                    JsonNode frame = MAPPER.readTree(text.getPayload());
                    if (predicate.test(frame)) return frame;
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }
        }
        return null;
    }

    private static List<String> snapshot(StubSession s) {
        List<String> frames = new ArrayList<>();
        synchronized (s.sent) {
            for (WebSocketMessage<?> message : s.sent) {
                if (message instanceof TextMessage text) frames.add(text.getPayload());
                else frames.add("<binary>");
            }
        }
        return frames;
    }

    /**
     * Minimal WebSocketSession stub: records downlink frames and the last close status. Frames
     * can arrive from worker threads, so the list is thread-safe.
     */
    private static final class StubSession implements WebSocketSession {
        final List<WebSocketMessage<?>> sent = Collections.synchronizedList(new ArrayList<>());
        volatile CloseStatus closeStatus;

        @Override public String getId() { return "ws-protocol-conformance"; }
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
        @Override public void sendMessage(WebSocketMessage<?> message) throws IOException { sent.add(message); }
        @Override public void close() throws IOException { close(CloseStatus.NORMAL); }
        @Override public void close(CloseStatus status) throws IOException { closeStatus = status; }
    }
}
