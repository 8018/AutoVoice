package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GatewayDownlinkLifecycleTest {
    private static VoiceGatewayHandler gateway(ConnectionQuota quota) {
        var online = new OnlineSpeechProvider() {
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError();
            }
            public String id() { return "test"; }
        };
        return new VoiceGatewayHandler(online, (text, ctx) -> Reply.ofText("unused"),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder().connectionQuota(quota).build());
    }

    @Test void duplicateRefusedAndShutdownWithBrokenCancel() {
        var quota = new ConnectionQuota(2);
        var first = DialogueWireRuntimeTest.session(new ArrayList<>());
        var second = DialogueWireRuntimeTest.session(new ArrayList<>());
        var rejected = DialogueWireRuntimeTest.session(new ArrayList<>());
        var calls = new AtomicInteger();
        try (var h = gateway(quota)) {
            var link = h.handshake().downlink();
            h.afterConnectionEstablished(first);
            var owner = h.handshake().connection(first);
            h.afterConnectionEstablished(first);
            assertSame(owner, h.handshake().connection(first));
            assertThrows(IllegalStateException.class, () -> link.register(first, owner.epoch));
            h.afterConnectionEstablished(second);
            h.afterConnectionEstablished(rejected);
            assertNull(h.handshake().connection(rejected));
            assertEquals(2, link.registrations());
            assertEquals(2, quota.activeFor(""));
            var other = h.handshake().connection(second);
            for (var state : List.of(owner, other)) {
                var news = new NewsStreamEndpoint(new TurnOutputPermit("u", "s"), ignored -> {});
                assertTrue(news.prepare(delta -> {}, () -> {
                    calls.incrementAndGet();
                    if (state == owner) throw new IllegalStateException("cancel failed");
                }));
                state.news.put("u", news);
            }
            h.close();
            h.afterConnectionClosed(first, CloseStatus.NORMAL);
            h.handleTransportError(second, new IllegalStateException());
            assertEquals(0, link.registrations());
            assertEquals(2, calls.get());
            assertTrue(owner.connExecutor.isShutdown() && other.connExecutor.isShutdown());
            assertEquals(0, quota.activeFor(""));
        }
    }

    @Test void oldHandleCannotSendOrRemoveNewRegistration() throws Exception {
        var link = new GatewayDownlink();
        var messages = new CopyOnWriteArrayList<String>();
        var socket = DialogueWireRuntimeTest.session(messages);
        assertThrows(IllegalStateException.class, () -> link.sendBinary(socket, new byte[1]));
        assertEquals(0, link.registrations());
        for (int epoch = 1; epoch <= 10_000; epoch++) {
            var old = link.register(socket, epoch);
            assertEquals(1, link.registrations());
            link.release(old);
            assertEquals(0, link.registrations());
            old.writer.join();
            assertEquals(0, old.writer.snapshot().bytes());
            assertFalse(old.writer.snapshot().writerAlive());
            link.ttsError(old, null, "s", "TTS_FAILED", "failed");
            assertFalse(link.sendTts(old, null, "s", Map.of()));
            assertEquals(0, link.registrations());
        }
        var old = link.register(socket, 10001);
        link.release(old);
        var current = link.register(socket, 10002);
        link.release(old);
        link.ttsError(old, null, "s", "TTS_FAILED", "failed");
        assertTrue(link.current(current));
        link.release(current);
        assertTrue(messages.isEmpty());
    }

    @Test void tinyBudgetStillDeliversErrorWhenItFits() throws Exception {
        var messages = new LinkedBlockingQueue<String>();
        var socket = new WebSocketSessionDecorator(DialogueWireRuntimeTest.session(new ArrayList<>())) {
            @Override public void sendMessage(WebSocketMessage<?> message) {
                messages.add(((TextMessage) message).getPayload());
            }
        };
        var link = new GatewayDownlink(128);
        var handle = link.register(socket, 1);
        try {
            assertFalse(link.sendTts(handle, null, null, Map.of("mime", "audio/wav",
                    "dataBase64", Base64.getEncoder().encodeToString(new byte[1024]))));
            String error = messages.poll(1, TimeUnit.SECONDS);
            assertNotNull(error);
            assertTrue(error.contains("DOWNLINK_OVERLOADED"));
            assertTrue(error.getBytes(StandardCharsets.UTF_8).length <= 128);
            assertTrue(link.current(handle));
        } finally {
            link.release(handle);
        }
    }

    @Test void fullWriterRejectsCriticalFramesAndClearsQueue() throws Exception {
        for (var kind : List.of(OutboundFrame.Kind.CONTROL, OutboundFrame.Kind.OTHER,
                OutboundFrame.Kind.REPLY, OutboundFrame.Kind.ACK, OutboundFrame.Kind.STREAM_END)) {
            var link = new GatewayDownlink();
            var socket = DialogueWireRuntimeTest.session(new ArrayList<>());
            var handle = link.register(socket, 1);
            var resume = new CompletableFuture<OutboundFrame.Claim>();
            var frame = new OutboundFrame(1, kind, null, 0, "{}", null, resume::join, result -> {});
            try {
                for (int i = 0; i < 256; i++) {
                    assertEquals(ConnectionWriter.Admission.ACCEPTED, link.submit(handle, frame));
                }
                assertEquals(ConnectionWriter.Admission.FULL, link.submit(handle, frame));
                assertFalse(link.current(handle));
                assertEquals(ConnectionWriter.Admission.CLOSED, link.submit(handle, frame));
            } finally {
                resume.complete(OutboundFrame.Claim.SEND);
                link.release(handle);
                handle.writer.join();
            }
            assertEquals(0, handle.writer.snapshot().frames());
            assertEquals(0, handle.writer.snapshot().bytes());
        }
    }

    @Test void ttsCountsEncodedFrameUntilBlockedTransportActuallyExits() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var socket = new WebSocketSessionDecorator(DialogueWireRuntimeTest.session(new ArrayList<>())) {
            @Override public void sendMessage(WebSocketMessage<?> message) {
                entered.countDown();
                try { resume.await(); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
        };
        Map<String,Object> response = Map.of("mime", "audio/wav", "text", "中文", "dataBase64", "AAAA");
        int size = GatewayCodec.encode("tts_response", response).getBytes(StandardCharsets.UTF_8).length;
        var link = new GatewayDownlink(size);
        var handle = link.register(socket, 1);
        try {
            assertTrue(link.sendTts(handle, null, null, response));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(size, handle.writer.snapshot().bytes());
            assertFalse(link.sendTts(handle, null, null, response));
            assertEquals(ConnectionWriter.Cause.FULL, handle.writer.snapshot().cause());
            link.release(handle);
            assertEquals(size, handle.writer.snapshot().bytes());
            assertEquals(0, link.registrations());
        } finally {
            resume.countDown();
            handle.writer.join();
        }
        assertEquals(0, handle.writer.snapshot().bytes());
    }
}
