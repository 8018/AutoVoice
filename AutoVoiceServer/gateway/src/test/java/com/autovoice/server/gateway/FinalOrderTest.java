package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.socket.*;

import java.util.*;
import java.util.concurrent.*;

import static com.autovoice.server.gateway.GatewayBusinessDialogueTest.JSON;
import static com.autovoice.server.gateway.GatewayWriteOrderTest.awaitWrites;
import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class FinalOrderTest {
    private static final String TEXT = "打开空调";

    private static final class Source implements OnlineSpeechProvider {
        final boolean streaming;
        final CompletableFuture<OnlineAsrSink> sink = new CompletableFuture<>();
        final CompletableFuture<OnlineSpeechResult> result = new CompletableFuture<>();

        Source(boolean streaming) { this.streaming = streaming; }
        public String id() { return "controlled"; }
        public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink audio, OnlineAsrSink asr) {
            if (!streaming) return null;
            return new OnlineSpeechStream() {
                public void append(byte[] pcm) {}
                public void cancel() {}
                public CompletableFuture<OnlineSpeechResult> finish() {
                    sink.complete(asr);
                    return result;
                }
            };
        }
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
            throw new AssertionError();
        }
        public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid,
                                                            OnlineAudioSink audio, OnlineAsrSink asr) {
            assertFalse(streaming);
            sink.complete(asr);
            return result;
        }
    }

    enum Scenario { SYNC_HIT, DUPLICATE, CANCEL, HIDDEN }

    @ParameterizedTest
    @CsvSource({"true,SYNC_HIT", "false,SYNC_HIT", "true,DUPLICATE", "false,DUPLICATE",
            "true,CANCEL", "false,CANCEL", "true,HIDDEN", "false,HIDDEN"})
    void finalPublication(boolean streaming, Scenario scenario) throws Exception {
        var source = new Source(streaming);
        var recording = new CountDownLatch(1);
        var resume = new CompletableFuture<Void>();
        String input = scenario == Scenario.HIDDEN ? "说说政 治领袖" : TEXT;
        var observed = new CompletableFuture<String>();
        var hit = Optional.of(new NluHit(input,
                Intent.of("1.0", "climate", "power_on", Map.of(), 1.0, "nlu", input)));
        var decision = new CompletableFuture<Optional<NluHit>>();
        if (scenario == Scenario.SYNC_HIT) decision.complete(hit);
        NluService nlu = text -> {
            observed.complete(text);
            return decision;
        };
        var records = new ConcurrentLinkedQueue<String>();
        if (scenario != Scenario.SYNC_HIT) resume.complete(null);
        var options = GatewayOptions.builder().safetyTimeoutMs(8000).recorder((uid, event) -> {
            records.add(event.payload().toString());
            if ("final_result".equals(event.payload().get("event"))) {
                recording.countDown();
                resume.orTimeout(5, TimeUnit.SECONDS).join();
            }
        }).build();
        try (var h = new VoiceGatewayHandler(source, (t,c) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                nlu, new SessionRegistry(), options)) {
            var s = new GatewayWriteOrderTest.Socket() {
                @Override public void sendMessage(WebSocketMessage<?> message) {
                    if (message instanceof TextMessage t && t.getPayload().contains("\"ready\"")) frames.add(t.getPayload());
                    else super.sendMessage(message);
                }
            };
            h.afterConnectionEstablished(s);
            var st = h.handshake().connection(s);
            h.handleMessage(s, new TextMessage(TestFixtures.HELLO_JSON));
            awaitWrites(st.writer);
            String sid = JSON.readTree(s.frames.remove()).at("/payload/sessionId").asText();
            h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg", "utt")));
            h.handleMessage(s, new BinaryMessage(new byte[]{1,2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            var asr = source.sink.get(2, TimeUnit.SECONDS);
            try {
                asr.onTurnEstablished();
                assertTrue(s.entered.await(2, TimeUnit.SECONDS));
                asr.onResult(" ", true);
                asr.onResult(null, true);
                var callback = CompletableFuture.runAsync(() -> asr.onResult(input, true));
                try {
                    if (scenario == Scenario.SYNC_HIT) {
                        assertTrue(recording.await(2, TimeUnit.SECONDS));
                    } else {
                        callback.get(2, TimeUnit.SECONDS);
                        asr.onResult("duplicate", true);
                        if (scenario == Scenario.CANCEL) {
                            h.handleMessage(s, new TextMessage(
                                    "{\"type\":\"cancel_turn\",\"payload\":{\"segmentId\":\"seg\"}}"));
                            asr.onResult("late", true);
                        }
                        decision.complete(hit);
                    }
                    assertEquals(input, observed.get(2, TimeUnit.SECONDS));
                    st.connExecutor.submit(() -> {}).get(2, TimeUnit.SECONDS);
                    assertNull(st.turns.snapshot().processing());
                } finally {
                    resume.complete(null);
                }
                callback.get(2, TimeUnit.SECONDS);
                source.result.complete(new OnlineSpeechResult(Reply.ofText("online"), input));
            } finally {
                s.release.countDown();
            }
            awaitWrites(st.writer);
            var types = new ArrayList<String>();
            for (String raw : s.frames) {
                if (raw.equals("binary")) continue;
                var frame = JSON.readTree(raw);
                String type = frame.path("type").asText();
                if ("reply".equals(type)) {
                    assertEquals("power_on", frame.at("/payload/intent/intent").asText());
                    if (scenario == Scenario.HIDDEN) {
                        assertTrue(frame.at("/payload/intent/rawSemantic").isMissingNode());
                        assertTrue(frame.at("/payload/asrText").isMissingNode());
                    } else {
                        assertEquals(TEXT, frame.at("/payload/asrText").asText());
                    }
                }
                if ("asr_partial".equals(type)) {
                    assertTrue(frame.at("/payload/isFinal").asBoolean());
                    assertEquals(TEXT, frame.at("/payload/text").asText());
                }
                if (Set.of("asr_turn_started", "asr_partial", "decision", "reply").contains(type)) types.add(type);
            }
            if (scenario == Scenario.HIDDEN) {
                assertFalse(s.frames.toString().contains(input));
                assertFalse(records.toString().contains(input));
                assertEquals(List.of("asr_turn_started", "decision", "reply"), types);
            } else if (scenario == Scenario.CANCEL) {
                assertEquals(List.of("asr_turn_started"), types);
            } else {
                assertEquals(List.of("asr_turn_started", "asr_partial", "decision", "reply"), types);
            }
        }
    }
}
