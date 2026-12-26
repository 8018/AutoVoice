package com.autovoice.server.gateway;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import static com.autovoice.server.gateway.TurnAdmission.*;
import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class AdmissionHistoryTest {
    private static Identity voice(int i) { return new Identity(1, "u"+i, "s"+i, null); }

    @Test void fullHistoryKeepsEveryUnexpiredIdentity() {
        var turns = new TurnAdmission<Integer>(1, () -> 0);
        for (int i = 1; i <= 4096; i++) {
            var ref = turns.register(voice(i)).ref();
            assertEquals(Decision.FINISHED, turns.finish(ref, Outcome.COMPLETE).decision());
        }
        var before = turns.snapshot();
        assertEquals(Decision.BUSY, turns.register(voice(4097)).decision());
        for (int i = 1; i <= 4096; i++) assertEquals(Decision.DUPLICATE, turns.register(voice(i)).decision());
        assertEquals(before, turns.snapshot());
    }

    // Both ConnectionTurnCoordinatorTest cases migrated to exact identity and permit semantics.
    @Test void candidatePromotedOnceOrCancelledWhileCurrentKeepsRunning() {
        for (boolean cancel : List.of(false, true)) {
            var turns = new TurnAdmission<Object>(1);
            var current = turns.register(voice(1)).ref();
            var first = new Object();
            assertSame(first, turns.offerAndConfirm(current, first, Evidence.NONE).start());
            var queued = turns.register(voice(2)).ref();
            var second = new Object();
            assertEquals(Decision.QUEUED, turns.offerAndConfirm(queued, second, Evidence.NONE).decision());
            assertSame(current, turns.snapshot().processing());
            assertSame(queued, turns.lookup(voice(2)));
            assertEquals(Decision.BUSY, turns.register(voice(3)).decision());
            if (cancel) {
                assertSame(second, turns.finish(queued, Outcome.CANCELLED).released().getFirst().work());
                assertNull(turns.lookup(voice(2)));
            }
            assertSame(cancel ? null : second, turns.finish(current, Outcome.COMPLETE).start());
            assertSame(cancel ? null : queued, turns.snapshot().processing());
            assertNull(turns.finish(current, Outcome.COMPLETE).start());
        }
    }

    @Test void mixedTextAndRealCaptureModel() throws Exception {
        for (boolean negotiated : List.of(false, true)) {
            var random = new Random(47);
            var inputs = new ArrayList<CaptureLifecycleTest.Input>();
            var expected = new ArrayList<String>();
            var actual = new CopyOnWriteArrayList<String>();
            StreamingAsrProvider asr = (ctx, sink) -> {
                var input = new CaptureLifecycleTest.Input();
                inputs.add(input);
                return input;
            };
            var provider = new ClassicOnlineSpeechProvider(asr, (text, ctx) -> {
                actual.add(text);
                return CompletableFuture.completedFuture(Reply.ofText("answer"));
            });
            try (var h = new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofText(text),
                    NluService.NONE, new SessionRegistry(), GatewayOptions.builder().turnTerminalEnabled(true).build())) {
                var s = open(h);
                receiveAndDrain(h, s, terminalHello(negotiated));
                var sid = parse(s.sent.getFirst()).at("/payload/sessionId").asText();
                var st = h.handshake().connection(s);
                // Oracle: only the latest capture can finish. Text displaces it, cancel consumes it.
                String current = null;
                var finished = new HashSet<Integer>();
                int opened = 0;
                for (int i = 0; i < 96; i++) {
                    String reply = null;
                    int op = random.nextInt(5);
                    if (op < 2 || current == null) {
                        current = "v" + i;
                        capture(h, s, sid, current);
                        opened++;
                    } else {
                        if (op == 2) {
                            reply = "seg-" + current;
                            finished.add(opened - 1);
                            expected.add("recognized");
                            h.handleMessage(s, new TextMessage(audioEnd(sid)));
                        } else if (op == 3) {
                            reply = "text-" + i;
                            expected.add("accepted");
                            h.handleMessage(s, new TextMessage(textRequest(sid, "r"+i, reply, "accepted")));
                        } else h.handleMessage(s, cancelSegment("seg-" + current));
                        current = null;
                    }
                    if (reply != null) awaitReplyFor(s, reply);
                    st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    assertEquals(expected, actual);
                    assertEquals(opened, inputs.size());
                    assertEquals(current, st.capture == null ? null : st.capture.ref.utteranceId());
                    for (int j = 0; j < opened; j++) {
                        var input = inputs.get(j);
                        assertArrayEquals(new byte[]{1}, input.bytes.toByteArray());
                        assertEquals(finished.contains(j) ? 1 : 0, input.finished.get());
                        boolean live = current != null && j == opened - 1;
                        assertEquals(live || finished.contains(j) ? 0 : 1, input.cancelled.get());
                    }
                }
            }
            for (var input : inputs) assertEquals(1, input.cancelled.get() + input.finished.get());
        }
    }
}
