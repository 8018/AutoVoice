package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GatewayDrainTest {
    private VoiceGatewayHandler gateway(long timeout) {
        var provider = new OnlineSpeechProvider() {
            public String id() { return "drain"; }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                throw new AssertionError();
            }
        };
        return new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofText(text),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().drainTimeoutMs(timeout).build());
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    @Test void lastFrameAndDetachedReceiptKeepDrainOpen() throws Exception {
        var messages = new CopyOnWriteArrayList<String>();
        var socket = DialogueWireRuntimeTest.session(messages);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var receipt = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var h = gateway(30000)) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            var writer = st.writer.writer;
            var results = new CopyOnWriteArrayList<OutboundFrame.Result>();
            assertEquals(ConnectionWriter.Admission.ACCEPTED, writer.tryEnqueue(new OutboundFrame(
                    st.epoch, OutboundFrame.Kind.REPLY, st, 0, "last", null,
                    () -> { writing.countDown(); await(release); return OutboundFrame.Claim.SEND; },
                    result -> { results.add(result); receipt.countDown(); await(finish); })));
            await(writing);
            h.beginDraining();
            assertFalse(h.drainComplete());
            release.countDown();
            await(receipt);
            assertEquals(java.util.List.of("last"), messages);
            h.afterConnectionClosed(socket, org.springframework.web.socket.CloseStatus.NORMAL);
            assertFalse(h.drainComplete());
            finish.countDown();
            assertTrue(writer.awaitSettled(5, TimeUnit.SECONDS));
            assertEquals(java.util.List.of(OutboundFrame.Result.WRITTEN), results);
            assertTrue(h.drainComplete());
        } finally { release.countDown(); finish.countDown(); }
    }

    @Test void admissionInProgressCannotBeMissed() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delegate = DialogueWireRuntimeTest.session(new CopyOnWriteArrayList<>());
        var socket = new org.springframework.web.socket.handler.WebSocketSessionDecorator(delegate) {
            @Override public int hashCode() {
                entered.countDown();
                await(release);
                return 1;
            }
        };
        try (var h = gateway(30000)) {
            var admission = CompletableFuture.runAsync(() -> h.afterConnectionEstablished(socket));
            try {
                await(entered);
                h.beginDraining();
                assertFalse(h.drainComplete());
            } finally { release.countDown(); }
            admission.get(3, TimeUnit.SECONDS);
            assertTrue(h.drainComplete());
        }
    }

    @Test void terminalHandoffAndQueuedFrameSettleInOrder() throws Exception {
        var messages = new CopyOnWriteArrayList<String>();
        var socket = DialogueWireRuntimeTest.session(messages);
        var handoff = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var h = gateway(30000)) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            var writer = st.writer.writer;
            var results = new CopyOnWriteArrayList<OutboundFrame.Result>();
            var replacement = new OutboundFrame(st.epoch, OutboundFrame.Kind.CONTROL, st, 0,
                    "terminal", null, () -> OutboundFrame.Claim.SEND, results::add);
            writer.tryEnqueue(new OutboundFrame(st.epoch, OutboundFrame.Kind.REPLY, st, 0, "revoked", null,
                    () -> OutboundFrame.Claim.REPLACE_WITH_TERMINAL, result -> {
                        results.add(result);
                        handoff.countDown();
                        await(release);
                        writer.replaceTerminal(replacement);
                    }));
            await(handoff);
            writer.tryEnqueue(new OutboundFrame(st.epoch, OutboundFrame.Kind.ACK, st, 0, "next", null,
                    () -> OutboundFrame.Claim.SEND, results::add));
            h.beginDraining();
            assertFalse(h.drainComplete());
            assertEquals(2, h.drainStatus().get("pendingReceipts"));
            release.countDown();
            assertTrue(writer.awaitSettled(5, TimeUnit.SECONDS));
            assertEquals(java.util.List.of("terminal", "next"), messages);
            assertEquals(java.util.List.of(OutboundFrame.Result.REPLACE_WITH_TERMINAL,
                    OutboundFrame.Result.WRITTEN, OutboundFrame.Result.WRITTEN), results);
            assertTrue(h.drainComplete());
            assertEquals(ConnectionWriter.Admission.CLOSED, writer.tryEnqueue(replacement));
        } finally { release.countDown(); }
    }

    @Test void queuedAndRecordingAreOutstandingBeforeWorkerStarts() {
        try (var h = gateway(30000)) {
            var socket = DialogueWireRuntimeTest.session(new CopyOnWriteArrayList<>());
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            var first = st.turns.offerText(new TurnAdmission.Identity(st.epoch,"a","a","a"),
                    new GatewayTurnCoordinator.Pending());
            var next = st.turns.replaceCapture(new TurnAdmission.Identity(st.epoch,"b","b",null));
            h.beginDraining();
            assertFalse(h.drainComplete());
            st.turns.offerAndConfirm(next.ref(), new GatewayTurnCoordinator.Pending(), TurnAdmission.Evidence.NONE);
            st.turns.finish(first.ref(), TurnAdmission.Outcome.COMPLETE);
            assertFalse(h.drainComplete());
            st.turns.finish(next.ref(), TurnAdmission.Outcome.COMPLETE);
            assertTrue(h.drainComplete());
        }
    }
}
