package com.autovoice.server.gateway;

import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class GatewayWriteOrderTest {
    static void awaitWrites(GatewayDownlink.WriterHandle handle) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (handle.writer.snapshot().frames() > 0) {
            assertTrue(System.nanoTime() < deadline, "writer did not drain");
            java.util.concurrent.locks.LockSupport.parkNanos(100_000);
        }
    }

    static VoiceGatewayHandler gateway() {
        var online = new OnlineSpeechProvider() {
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError();
            }
            public String id() { return "test"; }
        };
        return new VoiceGatewayHandler(online, (text, ctx) -> Reply.ofText("unused"),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().build());
    }

    static class Socket extends WebSocketSessionDecorator {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        Socket() { super(DialogueWireRuntimeTest.session(new ArrayList<>())); }

        @Override public void sendMessage(WebSocketMessage<?> message) {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            frames.add(message instanceof TextMessage text ? text.getPayload() : "binary");
        }
    }

    @Test void fullQueueRejectsHandshakeAndEndWithoutWritingPastFailure() throws Exception {
        for (boolean hello : List.of(true, false)) {
            var socket = new Socket();
            try (var h = gateway()) {
                h.afterConnectionEstablished(socket);
                var st = h.handshake().connection(socket);
                var link = h.handshake().downlink();
                try {
                    for (int i = 0; i < 256; i++) link.sendError(socket, null, "BUSY", "test", null);
                    assertTrue(socket.entered.await(2, TimeUnit.SECONDS));
                    if (hello) h.handleMessage(socket, new TextMessage(TestFixtures.HELLO_JSON));
                    else link.guarded(st.writer, this, () -> true).send(socket, "audio_reply_end", Map.of());
                    assertEquals(ConnectionWriter.Cause.FULL, st.writer.writer.snapshot().cause());
                } finally { socket.release.countDown(); }
                st.writer.writer.join();
                assertEquals(1, socket.frames.size());
                assertEquals(0, st.writer.writer.snapshot().bytes());
            }
        }
    }

    @Test void secondStreamCannotStealBinaryChannel() throws Exception {
        var socket = new Socket();
        try (var h = gateway()) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            var link = h.handshake().downlink();
            var first = link.guarded(st.writer, new Object(), () -> true);
            var second = link.guarded(st.writer, new Object(), () -> true);
            first.send(socket, "audio_reply_start", Map.of());
            assertTrue(socket.entered.await(2, TimeUnit.SECONDS));
            second.send(socket, "audio_reply_start", Map.of());
            second.sendBinary(socket, new byte[]{1});
            socket.release.countDown();
            awaitWrites(st.writer);
            assertEquals(ConnectionWriter.Cause.FAILURE, st.writer.writer.snapshot().cause());
            assertEquals(1, socket.frames.size());
        }
    }

    @Test void committedReplyCannotBecomeASecondTerminal() throws Exception {
        var socket = new Socket();
        try (var h = gateway()) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            st.turnTerminal = true;
            var link = h.handshake().downlink();
            var ref = new TurnRef(st.epoch, "u", "s", null, 1);
            var permit = new TurnOutputPermit("u", "s");
            var token = new TurnCompletion(st, ref, permit, link, false);
            st.owners.put(ref, new GatewayConnection.Owner(null, permit, token, new GatewayConnection.Operations()));
            token.result(out -> out.send(socket, "reply", Map.of("kind", "text", "text", "ok")));
            assertTrue(socket.entered.await(2, TimeUnit.SECONDS));
            assertNull(token.receipt());
            permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            token.discard();
            link.guarded(st.writer, ref, token::contentAllowed).sendPending(socket, "s");
            socket.release.countDown();
            awaitWrites(st.writer);
            assertEquals(OutboundFrame.Result.WRITTEN, token.receipt());
            assertEquals(1, socket.frames.size());
        }
    }

    @Test void legacyUnwrittenStreamCanBeDroppedWithoutDisconnecting() throws Exception {
        var socket = new Socket();
        try (var h = gateway()) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            var link = h.handshake().downlink();
            var ref = new TurnRef(st.epoch, "u", "s", null, 1);
            var permit = new TurnOutputPermit("u", "s");
            var token = new TurnCompletion(st, ref, permit, link, true);
            st.owners.put(ref, new GatewayConnection.Owner(null, permit, token, new GatewayConnection.Operations()));
            link.sendPending(socket, "s");
            assertTrue(socket.entered.await(2, TimeUnit.SECONDS));
            token.streamHead(out -> out.send(socket, "audio_reply_start", Map.of()));
            token.streamContent(out -> out.sendBinary(socket, new byte[]{1}));
            permit.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED);
            token.discard();
            link.sendPending(socket, "next");
            socket.release.countDown();
            awaitWrites(st.writer);
            assertTrue(link.current(st.writer));
            assertEquals(2, socket.frames.size());
            assertTrue(socket.frames.remove().contains("pending"));
            assertTrue(socket.frames.remove().contains("next"));
        }
    }

    @Test void revokeQueuedReply() throws Exception { revoke(false); }
    @Test void revokeAfterStreamHead() throws Exception { revoke(true); }

    private void revoke(boolean stream) throws Exception {
        var socket = new Socket();
        try (var h = gateway()) {
            h.afterConnectionEstablished(socket);
            var st = h.handshake().connection(socket);
            st.turnTerminal = true;
            var link = h.handshake().downlink();
            var ref = new TurnRef(st.epoch, "utterance", "segment", "request", 1);
            var permit = new TurnOutputPermit("utterance", "segment");
            var token = new TurnCompletion(st, ref, permit, link, false);
            st.owners.put(ref, new GatewayConnection.Owner(null, permit, token, new GatewayConnection.Operations()));
            try {
                var producer = CompletableFuture.runAsync(() -> {
                    if (stream) token.streamHead(out -> out.send(socket, "audio_reply_start", Map.of()));
                    else link.sendPending(socket, "segment");
                    if (stream) token.streamContent(out -> out.sendBinary(socket, new byte[]{1}));
                    token.result(out -> out.send(socket, stream ? "audio_reply_end" : "reply", Map.of("kind", "text", "text", "ok")));
                });
                assertTrue(socket.entered.await(2, TimeUnit.SECONDS));
                producer.get(1, TimeUnit.SECONDS);
                permit.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED);
            } finally { socket.release.countDown(); }
            assertTrue(socket.frames.poll(2, TimeUnit.SECONDS).contains(stream ? "audio_reply_start" : "pending"));
            var control = socket.frames.poll(2, TimeUnit.SECONDS);
            assertTrue(control.contains("SUPERSEDED") && control.contains("requestId"), control);
            assertTrue(socket.frames.isEmpty());
        }
    }
}
