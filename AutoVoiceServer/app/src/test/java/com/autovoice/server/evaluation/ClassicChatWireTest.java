package com.autovoice.server.evaluation;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.businesscatalog.context.LocationContextEnricher;

import com.autovoice.server.businesscatalog.TravelGuideProvider;

import com.autovoice.server.app.ClassicBackendConfig;
import com.autovoice.server.contracts.*;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.gateway.TurnRecognizer;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechqwenomni.QwenOmniRealtimeChatProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Production Classic routing, gateway and Qwen adapter with an isolated WebSocket peer. */
class ClassicChatWireTest {
    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
    private final AtomicInteger audioBytes = new AtomicInteger();

    @Test void enterSpeakFinishAndReturnToBusinessOnSameSocket() throws Exception {
        var client = new OkHttpClient();
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                @Override public void onMessage(WebSocket ws, String body) {
                    if (body.contains("session.update")) {
                        ws.send("{\"type\":\"session.updated\",\"session\":{}}");
                    } else if (body.contains("input_audio_buffer.append")) {
                        ws.send("{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\"用日语聊\"}");
                        ws.send("{\"type\":\"response.created\"}");
                        ws.send("{\"type\":\"response.audio.delta\",\"delta\":\"AQIDBA==\"}");
                        ws.send("{\"type\":\"response.audio_transcript.done\",\"transcript\":\"こんにちは\"}");
                        ws.send("{\"type\":\"response.done\"}");
                    }
                }
                @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
            }));
            server.start();
            var upstream = QwenOmniRealtimeChatProvider.create("fixture", "", null, null, null,
                    server.url("/chat").toString().replace("http:", "ws:"));
            var asr = new AtomicInteger();
            var business = new AtomicInteger();
            var classic = new ClassicBackendConfig().onlineSpeechProvider(
                    (pcm, ctx) -> asr.incrementAndGet() == 1 ? "陪我聊会儿天。" : "你好",
                    (text, ctx) -> {
                        business.incrementAndGet();
                        return CompletableFuture.completedFuture(Reply.ofText("普通回复"));
                    }, TravelGuideProvider.NONE, LocationContextEnricher.NONE, BusinessDialogue.NONE, true);
            var options = GatewayOptions.builder().authEnabled(true).authDevices(Map.of("fixture", "test"))
                    .realtimeChatProvider(upstream::open).build();
            try (var gateway = new VoiceGatewayHandler(classic, mock(TtsProvider.class), TurnRecognizer.NONE,
                    new SessionRegistry(), options)) {
                var socket = mock(WebSocketSession.class);
                when(socket.isOpen()).thenReturn(true);
                when(socket.getId()).thenReturn("classic-chat");
                when(socket.getAttributes()).thenReturn(new ConcurrentHashMap<>());
                doAnswer(call -> {
                    Object frame = call.getArgument(0);
                    if (frame instanceof TextMessage text) frames.add(json.readTree(text.getPayload()));
                    if (frame instanceof BinaryMessage audio) audioBytes.addAndGet(audio.getPayloadLength());
                    return null;
                }).when(socket).sendMessage(any());
                gateway.afterConnectionEstablished(socket);
                send(gateway, socket, "hello", Map.of("client", "test", "protocolVersion", "1.2",
                        "capabilities", List.of("realtime_chat_v1"), "deviceId", "fixture", "authToken", "test"));
                String sid = next("ready").required("sessionId").asText();
                command(gateway, socket, sid, "entry");
                assertEquals("enter_chat", next("reply").at("/intent/intent").asText());
                String id = UUID.randomUUID().toString();
                var chat = Map.<String,Object>of("sessionId", sid, "chatId", id);
                send(gateway, socket, "chat_start", chat);
                assertEquals(id, next("chat_ready").required("chatId").asText());
                gateway.handleMessage(socket, new BinaryMessage(new byte[640]));
                assertEquals("用日语聊", next("asr_partial").required("text").asText());
                assertEquals(24000, next("audio_reply_start").required("sampleRate").asInt());
                var end = next("audio_reply_end");
                assertEquals(id, end.required("chatId").asText());
                assertEquals("こんにちは", end.required("speakText").asText());
                assertEquals(4, audioBytes.get());
                assertEquals(1, asr.get());
                assertEquals(0, business.get());
                send(gateway, socket, "chat_finish", chat);
                command(gateway, socket, sid, "after");
                assertEquals("普通回复", next("reply").required("text").asText());
                assertEquals(2, asr.get());
                assertEquals(1, business.get());
                assertEquals(1, server.getRequestCount());
            }
        } finally {
            client.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
        }
    }

    private void command(VoiceGatewayHandler gateway, WebSocketSession socket, String sid, String id) throws Exception {
        send(gateway, socket, "audio_start", Map.of("sessionId", sid, "segmentId", id, "utteranceId", id,
                "sampleRate", 16000, "channels", 1, "encoding", "pcm_s16le"));
        gateway.handleMessage(socket, new BinaryMessage(new byte[640]));
        send(gateway, socket, "audio_end", Map.of("sessionId", sid, "durationMs", 20));
    }

    private void send(VoiceGatewayHandler gateway, WebSocketSession socket, String type, Map<String,Object> body)
            throws Exception {
        gateway.handleMessage(socket, new TextMessage(GatewayCodec.encode(type, body)));
    }

    private JsonNode next(String type) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var frame = frames.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            assertNotNull(frame, "missing " + type);
            String kind = frame.required("type").asText();
            assertNotEquals("error", kind, frame::toString);
            if (kind.equals(type)) return frame.required("payload");
        }
    }
}
