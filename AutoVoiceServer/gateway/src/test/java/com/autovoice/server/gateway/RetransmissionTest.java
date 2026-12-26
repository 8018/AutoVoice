package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class RetransmissionTest {
    @Test void voice() throws Exception { replay(false); }
    @Test void text() throws Exception { replay(true); }

    @Test void queuedSecondSegmentSharesOnlyItsOwnRejection() throws Exception {
        var calls = new AtomicInteger();
        var answer = new CompletableFuture<Reply>();
        var started = new CountDownLatch(1);
        var provider = new ClassicOnlineSpeechProvider((bytes, ctx) -> "recognized", (input, ctx) -> {
            calls.incrementAndGet();
            started.countDown();
            return answer;
        });
        try (var h = new VoiceGatewayHandler(provider, (input, ctx) -> Reply.ofText("unused"),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().build())) {
            var s = open(h);
            receiveAndDrain(h, s, terminalHello(false));
            var sid = parse(s.sent.getFirst()).at("/payload/sessionId").asText();
            capture(h, s, sid, "u");
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var second = new TextMessage(audioStartWithUtteranceId(sid, "second", "u"));
            h.handleMessage(s, second);
            h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            receiveAndDrain(h, s, second);
            assertTrue(terminals(s, "second").isEmpty());
            answer.complete(Reply.ofText("first"));
            awaitReplyFor(s, "seg-u");
            awaitType(s, "error");
            assertEquals(1, terminals(s, "seg-u").size());
            assertEquals(1, terminals(s, "second").size());
            assertEquals("DUPLICATE_TURN", terminals(s, "second").getFirst().at("/payload/code").asText());
            assertEquals(1, calls.get());
        }
    }

    private void replay(boolean text) throws Exception {
        for (boolean negotiated : new boolean[]{false, true}) {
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
                var st = h.handshake().connection(s);
                var retry = new TextMessage(text ? textRequest(sid, "u", "seg", "test")
                        : audioStartWithUtteranceId(sid, "seg", "u"));
                h.handleMessage(s, retry);
                if (!text) {
                    h.handleMessage(s, new BinaryMessage(new byte[]{1, 2}));
                    h.handleMessage(s, retry);
                    h.handleMessage(s, new BinaryMessage(new byte[]{3, 4}));
                    h.handleMessage(s, new TextMessage(audioEnd(sid)));
                }
                assertTrue(started.await(3, TimeUnit.SECONDS));
                h.handleMessage(s, retry);
                h.handleMessage(s, new TextMessage("{"));
                if (text) h.handleMessage(s, new TextMessage(textRequest(sid, "u", "other", "test")));
                GatewayWriteOrderTest.awaitWrites(st.writer);
                assertTrue(terminals(s, "seg").isEmpty(), s.sent.toString());
                assertEquals("INTERNAL", awaitType(s, "error").at("/payload/code").asText());
                assertFalse(awaitType(s, "error").path("payload").hasNonNull("segmentId"));
                if (text) assertEquals("DUPLICATE_REQUEST", terminals(s, "other").getFirst().at("/payload/code").asText());
                else assertArrayEquals(new byte[]{1, 2, 3, 4}, pcm.get());

                // Hold the prior frame in sendMessage until processing has retired the slot.
                synchronized (s.sent) {
                    h.handshake().downlink().sendError(s, st.ctx, "BUSY", "barrier", null);
                    answer.complete(Reply.ofText("answer"));
                    st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    assertNull(st.turns.snapshot().processing());
                    h.handleMessage(s, retry);
                }
                GatewayWriteOrderTest.awaitWrites(st.writer);
                assertEquals(1, terminals(s, "seg").size());
                assertEquals("answer", awaitReplyFor(s, "seg").at("/payload/text").asText());
                receiveAndDrain(h, s, retry);
                assertEquals(2, terminals(s, "seg").size());
                assertEquals(text ? "DUPLICATE_REQUEST" : "DUPLICATE_TURN",
                        terminals(s, "seg").getLast().at("/payload/code").asText());
                assertEquals(1, calls.get());
            }
        }
    }
}
