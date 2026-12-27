package com.autovoice.server.gateway;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;

import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.autovoice.server.gateway.VoiceGatewayHandlerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CaptureLifecycleTest {
    static class Input implements StreamingAsrSession {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final AtomicInteger finished = new AtomicInteger();
        final AtomicInteger cancelled = new AtomicInteger();
        final CountDownLatch released = new CountDownLatch(1);
        public void append(byte[] data) { bytes.writeBytes(data); }
        public CompletableFuture<String> finish() {
            finished.incrementAndGet();
            return CompletableFuture.completedFuture("recognized");
        }
        public void cancel() { cancelled.incrementAndGet(); released.countDown(); }
    }

    private static VoiceGatewayHandler handler(OnlineSpeechProvider provider, long timeout) {
        return new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                NluService.NONE, new SessionRegistry(),
                GatewayOptions.builder().turnTerminalEnabled(true).safetyTimeoutMs(timeout).build());
    }

    private static String init(VoiceGatewayHandler h, StubSession s, boolean terminal) throws Exception {
        receiveAndDrain(h, s, terminalHello(terminal));
        return parse(s.sent.getFirst()).at("/payload/sessionId").asText();
    }

    @Test void replayMatrix() throws Exception {
        for (boolean negotiated : new boolean[]{true, false})
            for (String state : new String[]{"control", "cancel", "processing", "completed", "full"})
                for (int phase = 0; phase < 3; phase++) replay(negotiated, state, phase);
    }

    private void replay(boolean negotiated, String state, int phase) throws Exception {
        var a = new Input();
        var b = new Input();
        var inputs = new ConcurrentLinkedQueue<Input>();
        var model = new AtomicInteger();
        var gate = new CompletableFuture<Reply>();
        var started = new CountDownLatch(1);
        StreamingAsrProvider asr = (ctx, sink) -> inputs.remove();
        try (var h = handler(new ClassicOnlineSpeechProvider(asr, (text, ctx) -> {
            if (model.incrementAndGet() == 1 && state.equals("processing")) {
                started.countDown();
                return gate;
            }
            return CompletableFuture.completedFuture(Reply.ofText("answer"));
        }), 5000)) {
            var s = open(h);
            var sid = init(h, s, negotiated);
            var st = h.handshake().connection(s);
            if (state.equals("full")) {
                for (int i = 0; i < 4095; i++) {
                    var r = st.turns.register(new TurnAdmission.Identity(st.epoch, "f" + i, "s" + i, null));
                    st.turns.finish(r.ref(), TurnAdmission.Outcome.COMPLETE);
                }
            } else if (!state.equals("control")) {
                inputs.add(a);
                capture(h, s, sid, "a");
                if (state.equals("cancel")) h.handleMessage(s, cancelSegment("seg-a"));
                else {
                    h.handleMessage(s, new TextMessage(audioEnd(sid)));
                    if (state.equals("processing")) assertTrue(started.await(3, TimeUnit.SECONDS));
                    else awaitReplyFor(s, "seg-a");
                }
            }
            inputs.add(b);
            capture(h, s, sid, "b");
            var ref = st.turns.snapshot().recording();
            if (phase > 0) h.handleMessage(s, new TextMessage(turnCommit("seg-b", "b")));
            if (phase == 2) {
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitReplyFor(s, "seg-b");
            }
            if (!state.equals("control")) {
                // Selection and enqueue can happen on different threads. An idle writer
                // does not imply the earlier turn has committed its terminal yet.
                if (negotiated && (state.equals("cancel") || state.equals("processing") && phase > 0)) {
                    var terminal = awaitType(s, "turn_terminal").path("payload");
                    assertEquals("seg-a", terminal.path("segmentId").asText());
                    assertEquals(state.equals("cancel") ? "CANCELLED" : "SUPERSEDED",
                            terminal.path("reason").asText());
                }
                GatewayWriteOrderTest.awaitWrites(st.writer);
                h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-a", "a")));
                h.handleMessage(s, new BinaryMessage(new byte[]{99}));
                GatewayWriteOrderTest.awaitWrites(st.writer);
                if (state.equals("processing") && phase == 0) {
                    assertTrue(terminals(s, "seg-a").isEmpty());
                } else assertTrue(terminals(s, "seg-a").stream().anyMatch(frame ->
                        (state.equals("full") ? "BUSY" : "DUPLICATE_TURN").equals(frame.at("/payload/code").asText())));
            }
            assertTrue(st.owners.get(ref).permit().allowsOutput(), state);
            gate.complete(Reply.ofText("a"));
            if (state.equals("processing") && phase == 0) {
                awaitReplyFor(s, "seg-a");
                assertEquals(1, terminals(s, "seg-a").size());
            }
            if (phase < 2) h.handleMessage(s, new TextMessage(audioEnd(sid)));
            h.handleMessage(s, new TextMessage(audioEnd(sid)));
            awaitReplyFor(s, "seg-b");
            assertEquals(1, terminals(s, "seg-b").size());
            assertArrayEquals(new byte[]{1}, b.bytes.toByteArray());
            assertEquals(1, b.finished.get());
            assertEquals(0, b.cancelled.get());
            assertEquals(1 + a.finished.get(), model.get());
            System.out.printf("terminal=%s state=%s phase=%d pcm=%s finish=%d cancel=%d reply=%d%n",
                    negotiated, state, phase, java.util.Arrays.toString(b.bytes.toByteArray()),
                    b.finished.get(), b.cancelled.get(), terminals(s, "seg-b").size());
        }
    }

    @Test void staleAttemptWithAnotherSegmentCannotEvictNewerRecording() {
        var turns = new TurnAdmission<String>(1);
        var old = turns.replaceCapture(new TurnAdmission.Identity(1, "a", "old", null));
        var next = turns.replaceCapture(new TurnAdmission.Identity(1, "b", "new", null));
        assertSame(old.ref(), next.released().getFirst().ref());
        var before = turns.snapshot();
        var replay = turns.replaceCapture(new TurnAdmission.Identity(1, "a", "retry", null));
        assertEquals(TurnAdmission.Decision.STALE, replay.decision());
        assertEquals(before, turns.snapshot());
        assertTrue(next.permit().allowsOutput());
        assertTrue(replay.actions().isEmpty());
    }

    @Test void resumedConsumerKeepsItsStreamAndProvider() throws Exception {
        for (boolean hybrid : new boolean[]{false, true}) {
            var first = new Input();
            var second = new Input();
            var opened = new AtomicInteger();
            var cancels = new AtomicInteger();
            StreamingAsrProvider asr = (ctx, sink) -> opened.incrementAndGet() == 1 ? first : second;
            LlmProvider model = (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("answer"));
            var travel = new TravelGuideProvider() {
                public void cancel(SessionContext ctx, String uid) { cancels.incrementAndGet(); }
            };
            var classic = new ClassicOnlineSpeechProvider(asr, model, travel);
            try (var provider = hybrid ? new HybridBusinessChatSpeechProvider(asr,
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText),
                    new ClassicOnlineSpeechProvider(asr, model)) : null;
                 var h = handler(hybrid ? provider : classic, 5000)) {
                var old = open(h);
                var sid = init(h, old, true);
                capture(h, old, sid, "a");
                var next = open(h);
                receiveAndDrain(h, next, new TextMessage(helloWithSessionId(sid)));
                capture(h, next, sid, "a");
                h.afterConnectionClosed(old, CloseStatus.NORMAL);
                h.handleMessage(next, new TextMessage(audioEnd(sid)));
                awaitReplyFor(next, "seg-a");
                assertEquals(0, cancels.get());
                assertEquals(1, first.cancelled.get());
                assertEquals(0, first.finished.get());
                assertEquals(0, second.cancelled.get());
                assertEquals(1, second.finished.get());
                System.out.printf("hybrid=%s shared consumers=%d providerCancel=%d%n", hybrid, opened.get(), cancels.get());
            }
        }
    }

    @Test void closeDuringOpen() throws Exception { lateOpen(true); }
    @Test void replaceDuringOpen() throws Exception { lateOpen(false); }

    private void lateOpen(boolean close) throws Exception {
        var second = new Input();
        var input = new Input();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        StreamingAsrProvider asr = (ctx, sink) -> {
            if (entered.getCount() == 0) return second;
            entered.countDown();
            release.orTimeout(5, TimeUnit.SECONDS).join();
            return input;
        };
        try (var h = handler(new ClassicOnlineSpeechProvider(asr,
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("answer"))), 5000)) {
            var s = open(h);
            var sid = init(h, s, true);
            var start = CompletableFuture.runAsync(() ->
                    h.handleMessage(s, new TextMessage(audioStartWithUtteranceId(sid, "seg-a", "a"))));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            if (close) h.afterConnectionClosed(s, CloseStatus.NORMAL);
            else capture(h, s, sid, "b");
            release.complete(null);
            start.get(3, TimeUnit.SECONDS);
            assertEquals(1, input.cancelled.get());
            assertEquals(0, input.finished.get());
            if (!close) {
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitReplyFor(s, "seg-b");
                assertEquals(1, second.finished.get());
                assertEquals(0, second.cancelled.get());
            }
        }
    }

    @Test void matchingCloseOnlyCancelsItsOwnInput() throws Exception {
        for (boolean matching : new boolean[]{true, false}) {
            var input = new Input();
            var calls = new AtomicInteger();
            var classic = new ClassicOnlineSpeechProvider((StreamingAsrProvider) (ctx, sink) -> input, (text, ctx) -> {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(Reply.ofText("answer"));
            });
            var provider = new GatewayBusinessDialogueTest.Provider() {
                public OnlineSpeechStream openStream(SessionContext ctx, String uid, OnlineAudioSink sink, OnlineAsrSink asr) {
                    return classic.openStream(ctx, uid, sink, asr);
                }
            };
            try (var h = new GatewayBusinessDialogueTest.Harness(new GatewayBusinessDialogueTest.Port(), provider)) {
                h.hello(true);
                var audio = h.audio("a");
                audio.put("businessContext", GatewayBusinessDialogueTest.context());
                h.send("audio_start", audio);
                h.handler.handleMessage(h.socket, new BinaryMessage(new byte[]{1}));
                h.send("dialogue_event", Map.of("sessionId", h.sessionId, "eventId", "close1", "event", "CLOSE",
                        "businessTaskId", matching ? "task1" : "other", "baseRevision", 1, "reason", "USER_CANCELLED"));
                h.waitFor(() -> h.count("dialogue_event_result") == 1);
                h.send("audio_end", Map.of("sessionId", h.sessionId, "durationMs", 100));
                if (!matching) h.waitFor(() -> h.count("reply") == 1);
                assertEquals(matching ? 1 : 0, input.cancelled.get());
                assertEquals(matching ? 0 : 1, input.finished.get());
                assertEquals(matching ? 0 : 1, calls.get());
                assertEquals(matching ? 0 : 1, h.count("reply"));
            }
        }
    }

    @Test void failedOpenOrAppendFallsBackOnceAndStaleEndCannotTakeReplacement() throws Exception {
        for (boolean failedOpen : new boolean[]{true, false}) {
            var broken = new Input() {
                public void append(byte[] data) { throw new IllegalStateException("append"); }
            };
            var batch = new Input();
            var opens = new AtomicInteger();
            StreamingAsrProvider asr = (ctx, sink) -> {
                if (opens.incrementAndGet() > 1) return batch;
                if (failedOpen) throw new IllegalStateException("open");
                return broken;
            };
            try (var h = handler(new ClassicOnlineSpeechProvider(asr,
                    (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("answer"))), 5000)) {
                var s = open(h);
                var sid = init(h, s, true);
                capture(h, s, sid, "b");
                h.handleMessage(s, new TextMessage(audioEnd(sid).replace("durationMs", "segmentId\":\"old\",\"durationMs")));
                assertNotNull(h.handshake().connection(s).capture);
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitReplyFor(s, "seg-b");
                assertNull(h.handshake().connection(s).capture);
                assertEquals(failedOpen ? 0 : 1, broken.cancelled.get());
                assertEquals(1, batch.finished.get());
                assertArrayEquals(new byte[]{1}, batch.bytes.toByteArray());
            }
        }
    }

    @Test void classic() throws Exception { authorization(false); }
    @Test void hybrid() throws Exception { authorization(true); }

    private void authorization(boolean hybrid) throws Exception {
        for (String reason : new String[]{"cancel", "text", "replace", "queuedCancel", "timeout", "normal"}) {
            var old = new Input();
            var next = new Input();
            var calls = new CopyOnWriteArrayList<String>();
            var opens = new AtomicInteger();
            StreamingAsrProvider asr = (ctx, sink) -> opens.incrementAndGet() == 1 ? old : next;
            LlmProvider model = (text, ctx) -> {
                calls.add(text);
                return CompletableFuture.completedFuture(Reply.ofText("answer"));
            };
            var tools = new CopyOnWriteArrayList<String>();
            var cancels = new CopyOnWriteArrayList<String>();
            var travel = new TravelGuideProvider() {
                public Reply prepare(Reply reply, String text, SessionContext ctx, String uid, OnlineAudioSink sink) {
                    tools.add(uid);
                    return reply;
                }
                public void cancel(SessionContext ctx, String uid) { cancels.add(uid); }
            };
            var classic = new ClassicOnlineSpeechProvider(asr, model, travel);
            try (var provider = hybrid ? new HybridBusinessChatSpeechProvider(asr,
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText),
                    new ClassicOnlineSpeechProvider(asr, model)) : null;
                 var h = handler(hybrid ? provider : classic, reason.equals("timeout") ? 300 : 5000)) {
                var s = open(h);
                var sid = init(h, s, true);
                var st = h.handshake().connection(s);
                capture(h, s, sid, "a");
                var block = new CompletableFuture<Void>();
                try {
                    switch (reason) {
                        case "cancel" -> h.handleMessage(s, cancelSegment("seg-a"));
                        case "text" -> {
                            h.handleMessage(s, new TextMessage(textRequest(sid, "r", "seg-t", "accepted")));
                            awaitReplyFor(s, "seg-t");
                        }
                        case "replace" -> capture(h, s, sid, "b");
                        case "normal" -> {
                            h.handleMessage(s, new TextMessage(audioEnd(sid)));
                            awaitReplyFor(s, "seg-a");
                        }
                        default -> {
                            st.connExecutor.execute(block::join);
                            h.handleMessage(s, new TextMessage(audioEnd(sid)));
                            if (reason.equals("queuedCancel")) h.handleMessage(s, cancelSegment("seg-a"));
                            else {
                                awaitType(s, "turn_terminal");
                                assertTrue(old.released.await(3, TimeUnit.SECONDS));
                            }
                        }
                    }
                } finally { block.complete(null); }
                st.connExecutor.submit(() -> {}).get(3, TimeUnit.SECONDS);
                boolean normal = reason.equals("normal");
                System.out.printf("%s %s finish=%s cancel=%s model=%s prepare=%s providerCancel=%s%n",
                        hybrid ? "hybrid" : "classic", reason, old.finished, old.cancelled, calls, tools, cancels);
                assertEquals(normal ? 1 : 0, tools.stream().filter("a"::equals).count());
                // No travel operation exists during capture. Only the exact ASR stream may be cancelled.
                assertTrue(cancels.isEmpty(), "unexpected cancellation by business ID: " + cancels);
                if (!reason.equals("replace")) assertNull(st.capture);
                assertNull(st.anonymous);
                assertEquals(normal ? 1 : 0, old.finished.get(), reason);
                assertEquals(normal ? 0 : 1, old.cancelled.get(), reason);
                assertEquals(normal ? 1 : 0, calls.stream().filter("recognized"::equals).count());
                if (!reason.equals("replace")) capture(h, s, sid, "b");
                h.handleMessage(s, new TextMessage(audioEnd(sid)));
                awaitReplyFor(s, "seg-b");
                assertEquals(1, next.finished.get());
                assertEquals(0, next.cancelled.get());
            }
        }
    }
}
