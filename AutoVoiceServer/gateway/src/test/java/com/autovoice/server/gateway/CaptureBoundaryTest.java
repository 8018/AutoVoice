package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CaptureBoundaryTest {
    @TestFactory List<DynamicTest> boundaries() {
        List<DynamicTest> tests = new ArrayList<>();
        for (boolean streaming : List.of(false, true))
            for (boolean terminal : List.of(false, true))
                for (String input : List.of("drain", "missing", "business", "rate", "badPayload",
                        "replace", "retry", "drainRetry", "drainOnly", "badText", "badRequest")) {
                    String name = input + " streaming=" + streaming + " terminal=" + terminal;
                    tests.add(DynamicTest.dynamicTest(name, () -> check(streaming, terminal, input)));
                }
        return tests;
    }

    private void check(boolean streaming, boolean terminal, String input) throws Exception {
        var opens = new CopyOnWriteArrayList<String>();
        var results = new CopyOnWriteArrayList<String>();
        var provider = new OnlineSpeechProvider() {
            public String id() { return "capture"; }
            public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink out, OnlineAsrSink asr) {
                opens.add(uid);
                if (!streaming) return null;
                return new OnlineSpeechStream() {
                    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    public void append(byte[] pcm) { bytes.writeBytes(pcm); }
                    public void cancel() {}
                    public CompletableFuture<OnlineSpeechResult> finish() {
                        return recordResult("stream", uid, bytes.toByteArray());
                    }
                };
            }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                return recordResult("batch", uid, pcm);
            }
            private CompletableFuture<OnlineSpeechResult> recordResult(String mode, String uid, byte[] pcm) {
                results.add(mode + "/" + uid + Arrays.toString(pcm));
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("answer"), ""));
            }
        };
        try (var h = new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().turnTerminalEnabled(terminal).build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(true));
            var sid = parse(s.sent.getFirst()).at("/payload/sessionId").asText();
            capture(h, s, sid, "b");
            h.handleMessage(s, new TextMessage(turnCommit("seg-b", "b")));
            if (input.startsWith("drain")) h.beginDraining();
            String a = audioStartWithUtteranceId(sid, "seg-a", "a");
            String b = audioStartWithUtteranceId(sid, "seg-b", "b");
            String frame = switch (input) {
                case "drainOnly" -> null;
                case "retry", "drainRetry" -> b;
                case "missing" -> a.replace("\"channels\":1,", "");
                case "business" -> a.replace("\"channels\":1", "\"businessContext\":{},\"channels\":1");
                case "rate" -> a.replace("16000", "8000");
                case "badPayload" -> "{\"type\":\"audio_start\",\"payload\":[]}";
                case "badText" -> "broken \"audio_start\"";
                case "badRequest" -> "{\"type\":\"text_request\",\"payload\":{\"segmentId\":\"seg-b\"}}";
                default -> a;
            };
            if (frame != null) h.handleMessage(s, new TextMessage(frame));
            boolean replace = input.equals("replace");
            GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
            if (!replace) assertTrue(terminals(s, "seg-b").isEmpty());
            if (List.of("missing", "business", "badPayload", "badText", "badRequest").contains(input)) {
                synchronized (s.sent) {
                    var errors = s.sent.stream().filter(TextMessage.class::isInstance)
                            .map(VoiceGatewayHandlerTest::parse)
                            .filter(f -> "error".equals(f.path("type").asText())).toList();
                    assertEquals(1, errors.size());
                    var payload = errors.getFirst().path("payload");
                    for (String id : List.of("segmentId", "utteranceId", "requestId")) assertFalse(payload.has(id));
                }
            }
            h.handleMessage(s, new BinaryMessage(new byte[]{9, 9}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            String segment = replace ? "seg-a" : "seg-b";
            awaitReplyFor(s, segment);
            GatewayWriteOrderTest.awaitWrites(h.handshake().connection(s).writer);
            assertEquals(1, terminals(s, segment).size());
            assertEquals(replace ? List.of("b", "a") : List.of("b"), opens);
            String expected = switch (input) {
                case "replace" -> "a[9, 9]";
                case "retry", "drainRetry", "drainOnly", "badText", "badRequest" -> "b[1, 9, 9]";
                default -> "b[1]";
            };
            assertEquals(List.of((streaming ? "stream/" : "batch/") + expected), results);
        }
    }
}
