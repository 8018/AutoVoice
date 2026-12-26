package com.autovoice.server.gateway;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.ByteString;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeChatWireTest {
    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
    private final List<byte[]> upstream = new CopyOnWriteArrayList<>();
    private final CountDownLatch releaseReceipt = new CountDownLatch(1);
    private final CompletableFuture<WebSocketSession> firstFrameHandled = new CompletableFuture<>();

    @Test void firstPcmSentOnChatReadySurvivesDelayedWriteReceipt() throws Exception {
        try (var server = new MockWebServer(); var gateway = gateway()) {
            server.enqueue(new MockResponse().withWebSocketUpgrade(endpoint(gateway)));
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            var client = new StandardWebSocketClient().execute(new AbstractWebSocketHandler() {
                @Override protected void handleTextMessage(WebSocketSession session, TextMessage message)
                        throws IOException {
                    received.add(json.readTree(message.getPayload()));
                }
                @Override protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
                    // Ignore synthesized speech for the entry turn.
                }
            }, "ws://127.0.0.1:" + server.getPort() + "/ws").get(5, TimeUnit.SECONDS);
            try {
                client.sendMessage(new TextMessage(GatewayCodec.encode("hello", Map.of(
                        "client", "autovoice-android", "protocolVersion", "1.1",
                        "capabilities", List.of("realtime_chat_v1")))));
                String sid = await("ready").required("sessionId").asText();
                client.sendMessage(new TextMessage(VoiceGatewayHandlerTest.audioStartWithUtteranceId(sid, "s", "s")));
                client.sendMessage(new BinaryMessage(new byte[]{1, 2}));
                client.sendMessage(new TextMessage(VoiceGatewayHandlerTest.audioEnd(sid)));
                await("reply");
                String chatId = UUID.randomUUID().toString();
                client.sendMessage(new TextMessage(GatewayCodec.encode("chat_start",
                        Map.of("sessionId", sid, "chatId", chatId))));
                assertEquals(chatId, await("chat_ready").required("chatId").asText());
                byte[] pcm = {3, 4, 5, 6};
                client.sendMessage(new BinaryMessage(pcm));
                var socket = firstFrameHandled.get(5, TimeUnit.SECONDS);
                releaseReceipt.countDown();
                GatewayWriteOrderTest.awaitWrites(gateway.handshake().connection(socket).writer);
                assertEquals(1, upstream.size(), "first chat PCM must reach upstream exactly once");
                assertArrayEquals(pcm, upstream.getFirst());
            } finally {
                releaseReceipt.countDown();
                client.close();
            }
        }
    }

    private JsonNode await(String type) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var event = received.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertNotNull(event, "waiting for " + type);
            String actual = event.path("type").asText();
            assertNotEquals("error", actual, event::toString);
            if (type.equals(actual)) return event.required("payload");
        }
    }

    private WebSocketListener endpoint(VoiceGatewayHandler gateway) {
        return new WebSocketListener() {
            private WebSocketSession socket;
            private int binaryCount;

            @Override public void onOpen(WebSocket ws, Response response) {
                socket = new WebSocketSessionDecorator(new VoiceGatewayHandlerTest.StubSession()) {
                    @Override public void sendMessage(WebSocketMessage<?> message) throws IOException {
                        if (message instanceof TextMessage text) {
                            if (!ws.send(text.getPayload())) throw new IOException("text send failed");
                            // Let OkHttp flush to the peer, withholding only the gateway writer receipt.
                            if ("chat_ready".equals(json.readTree(text.getPayload()).path("type").asText())) {
                                try {
                                    if (!releaseReceipt.await(10, TimeUnit.SECONDS)) throw new IOException("receipt timeout");
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IOException(e);
                                }
                            }
                        } else if (message instanceof BinaryMessage binary) {
                            if (!ws.send(ByteString.of(binary.getPayload()))) throw new IOException("binary send failed");
                        }
                    }
                };
                gateway.afterConnectionEstablished(socket);
            }

            @Override public void onMessage(WebSocket ws, String text) {
                gateway.handleMessage(socket, new TextMessage(text));
            }

            @Override public void onMessage(WebSocket ws, ByteString bytes) {
                gateway.handleMessage(socket, new BinaryMessage(bytes.toByteArray()));
                if (++binaryCount == 2) firstFrameHandled.complete(socket);
            }

            @Override public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
            }
        };
    }

    private VoiceGatewayHandler gateway() {
        var online = new OnlineSpeechProvider() {
            public String id() { return "wire-test"; }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                var intent = Intent.of("1.0", "conversation", "enter_chat", Map.of(), 1, "chat", null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofAction(intent, "chat"), ""));
            }
        };
        var options = GatewayOptions.builder().newsEnabled(false)
                .realtimeChatProvider((ctx, sink) -> new RealtimeChatSession() {
                    public void appendAudio(byte[] pcm) { upstream.add(pcm.clone()); }
                    public void close() {}
                }).build();
        return new VoiceGatewayHandler(online, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1, 2}),
                NluService.NONE, new SessionRegistry(), options);
    }
}
