package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class AdmissionIsolationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void voice(boolean negotiated) throws Exception { check(false, negotiated, false); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyVoiceWithSegment(boolean negotiated) throws Exception { check(false, negotiated, true); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void text(boolean negotiated) throws Exception { check(true, negotiated, false); }

    private void check(boolean text, boolean negotiated, boolean legacy) throws Exception {
        var calls = new AtomicInteger();
        var pcm = new AtomicReference<byte[]>();
        var started = new CountDownLatch(1);
        var answer = new CompletableFuture<Reply>();
        var provider = new ClassicOnlineSpeechProvider((bytes, ctx) -> {
            pcm.set(bytes);
            return "recognized";
        }, (input, ctx) -> {
            calls.incrementAndGet();
            started.countDown();
            return answer;
        });
        try (var h = new VoiceGatewayHandler(provider, (input, ctx) -> Reply.ofText("unused"),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().turnTerminalEnabled(true).build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(negotiated));
            var sid = parse(s.sent.getFirst()).at("/payload/sessionId").asText();
            var original = text ? textRequest(sid, "u", "seg", "test") : audioStartWithUtteranceId(sid, "seg", "u");
            if (legacy) original = original.replace(",\"utteranceId\":\"u\"", "");
            var unsupported = original.replace("\"payload\":{",
                    "\"payload\":{\"navigationContext\":{\"turnId\":\"t1\",\"base\":null},");
            var badFormat = original.replace("\"sampleRate\":16000", "\"sampleRate\":8000");
            h.handleMessage(s, new TextMessage(original));
            if (!text) {
                h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
                if (negotiated) {
                    reject(h, s, unsupported,
                            "UNSUPPORTED_CAPABILITY", null, null);
                } else {
                    reject(h, s, badFormat, "INVALID_REQUEST", null, null);
                }
                h.handleMessage(s, new BinaryMessage(new byte[]{3, 4}));
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
            }
            assertTrue(started.await(3, TimeUnit.SECONDS));
            reject(h, s, original.replace(sid, "wrong"), "BAD_SESSION", null, null);
            reject(h, s, unsupported,
                    "UNSUPPORTED_CAPABILITY", null, null);
            if (text) {
                reject(h, s, textRequest(sid, "u", "seg", " "), "BAD_TEXT_REQUEST", null, null);
                reject(h, s, original.replace("\"utteranceId\":\"u\"", "\"utteranceId\":\"v\""),
                        "DUPLICATE_REQUEST", null, null);
                reject(h, s, textRequest(sid, "v", "seg", " "), "BAD_TEXT_REQUEST", "seg", "v");
                reject(h, s, textRequest(sid, "u", "other", "test"), "DUPLICATE_REQUEST", "other", "u");
            } else {
                assertArrayEquals(new byte[]{1, 2}, pcm.get());
                reject(h, s, audioStartWithUtteranceId(sid, "seg", ""), "INVALID_REQUEST", null, null);
                reject(h, s, audioStartWithUtteranceId(sid, "seg", "v")
                        .replace("\"payload\":{", "\"payload\":{\"requestMemory\":{},"),
                        "UNSUPPORTED_CAPABILITY", null, null);
                reject(h, s, badFormat, "INVALID_REQUEST", null, null);
                reject(h, s, audioStartWithUtteranceId(sid, "seg", "v"), "DUPLICATE_TURN", null, null);
                reject(h, s, audioStartWithUtteranceId("wrong", "other", "u"), "BAD_SESSION", "other", null);
            }
            answer.complete(Reply.ofText("once"));
            assertEquals("once", awaitReplyFor(s, "seg").at("/payload/text").asText());
            GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
            assertEquals(1, terminals(s, "seg").stream()
                    .filter(frame -> !"v".equals(frame.at("/payload/requestId").asText())).count());
            assertEquals(1, calls.get());
        } finally {
            answer.complete(Reply.ofText("cleanup"));
        }
    }

    private void reject(VoiceGatewayHandler h, StubSession s, String frame, String code, String segment, String request) {
        int before = s.sent.size();
        receiveAndDrain(h, s, new TextMessage(frame));
        synchronized (s.sent) {
            var errors = s.sent.stream().skip(before).filter(TextMessage.class::isInstance)
                    .map(VoiceGatewayHandlerTest::parse).filter(f -> "error".equals(f.path("type").asText())).toList();
            assertEquals(1, errors.size());
            var body = errors.getFirst().path("payload");
            assertEquals(code, body.path("code").asText());
            assertEquals(segment, body.path("segmentId").asText(null));
            assertEquals(request, body.path("requestId").asText(null));
            if (segment == null) assertFalse(body.has("segmentId") || body.has("requestId"));
        }
    }
}
