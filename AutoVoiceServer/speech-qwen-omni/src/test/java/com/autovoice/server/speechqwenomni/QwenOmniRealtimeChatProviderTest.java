package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.RealtimeChatSession;
import com.autovoice.server.contracts.RealtimeChatSink;
import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QwenOmniRealtimeChatProviderTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final MockWebServer server = new MockWebServer();

    @AfterEach void close() throws Exception { server.close(); }

    @Test
    void fallsBackToSharedBeijingEndpointWhenWorkspaceIdIsMissing() {
        assertEquals(
                "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3.5-omni-plus-realtime",
                QwenOmniRealtimeChatProvider.resolveEndpoint("", QwenOmniRealtimeChatProvider.DEFAULT_MODEL,
                        QwenOmniRealtimeChatProvider.DEFAULT_ENDPOINT_TEMPLATE));
        assertEquals(
                "wss://business.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model="
                        + "qwen3.5-omni-plus-realtime",
                QwenOmniRealtimeChatProvider.resolveEndpoint("business",
                        QwenOmniRealtimeChatProvider.DEFAULT_MODEL,
                        QwenOmniRealtimeChatProvider.DEFAULT_ENDPOINT_TEMPLATE));
    }

    @Test
    void usesPlusRealtimeAndStreamsContinuouslyWithoutCancellingOnSpeechStart() throws Exception {
        List<String> clientEvents = new CopyOnWriteArrayList<>();
        CountDownLatch appendSeen = new CountDownLatch(1);
        server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onMessage(WebSocket ws, String text) {
                clientEvents.add(text);
                if (text.contains("session.update")) ws.send(UPDATED);
                if (text.contains("input_audio_buffer.append")) {
                    appendSeen.countDown();
                    ws.send("{\"type\":\"response.created\"}");
                    ws.send("{\"type\":\"input_audio_buffer.speech_started\"}");
                    ws.send("{\"type\":\"conversation.item.input_audio_transcription.delta\","
                            + "\"text\":\"今天天\",\"stash\":\"气\"}");
                    ws.send("{\"type\":\"conversation.item.input_audio_transcription.completed\","
                            + "\"transcript\":\"今天天气\"}");
                    ws.send("{\"type\":\"response.audio.delta\",\"delta\":\""
                            + Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}) + "\"}");
                    ws.send("{\"type\":\"response.audio_transcript.done\",\"transcript\":\"hello\"}");
                    ws.send("{\"type\":\"response.done\"}");
                    ws.send("{\"type\":\"response.created\"}");
                    ws.send("{\"type\":\"response.audio.delta\",\"delta\":\""
                            + Base64.getEncoder().encodeToString(new byte[]{4, 5}) + "\"}");
                    ws.send("{\"type\":\"response.audio_transcript.done\",\"transcript\":\"new reply\"}");
                    ws.send("{\"type\":\"response.done\"}");
                }
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
        }));

        CountDownLatch speechStarted = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<byte[]> audio = new AtomicReference<>();
        List<String> transcripts = new CopyOnWriteArrayList<>();
        QwenOmniRealtimeChatProvider provider = provider();
        RealtimeChatSession session = provider.open(context(), new RealtimeChatSink() {
            @Override public void onUserSpeechStarted() { speechStarted.countDown(); }
            @Override public void onUserTranscript(String text, boolean isFinal) {
                transcripts.add(text + ":" + isFinal);
            }
            @Override public void onChunk(byte[] pcm) { audio.set(pcm); }
            @Override public void onComplete(String text, Intent intent, String asrText) {
                completed.countDown();
            }
        });

        session.appendAudio(new byte[]{9, 8, 7, 6});
        assertTrue(appendSeen.await(2, TimeUnit.SECONDS));
        assertTrue(speechStarted.await(2, TimeUnit.SECONDS));
        assertTrue(completed.await(2, TimeUnit.SECONDS));
        // speech_started 后旧回答被输出门拦截；下一回答正常播出，且未发送 response.cancel。
        assertArrayEquals(new byte[]{4, 5}, audio.get());
        assertEquals(List.of("今天天气:false", "今天天气:true"), transcripts);
        assertFalse(clientEvents.stream().anyMatch(value -> value.contains("response.cancel")));

        JsonNode update = JSON.readTree(clientEvents.get(0));
        assertEquals("session.update", update.path("type").asText());
        assertEquals("semantic_vad", update.at("/session/turn_detection/type").asText());
        assertTrue(update.at("/session/enable_input_audio_transcription").asBoolean());
        assertEquals("qwen3-asr-flash-realtime",
                update.at("/session/input_audio_transcription/model").asText());
        assertEquals(16_000, update.at("/session/audio/input/format/sample_rate").asInt());
        assertEquals(24_000, update.at("/session/audio/output/format/sample_rate").asInt());
        assertEquals("exit_chat", update.at("/session/tools/0/name").asText());
        String instructions = update.at("/session/instructions").asText();
        assertTrue(instructions.contains("current user audio"));
        assertTrue(instructions.contains("chat prompt"));
        assertTrue(instructions.contains("follow their speech again"));
        assertTrue(instructions.contains("translation request applies only to that turn"));
        assertTrue(instructions.contains("otherwise use Chinese"));

        session.close();
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertTrue(request.getPath().contains("workspace/qwen3.5-omni-plus-realtime"));
        assertEquals("Bearer key", request.getHeader("Authorization"));
    }

    @Test
    void mapsExitChatFunctionCallToConversationIntent() throws Exception {
        AtomicReference<WebSocket> peer = new AtomicReference<>();
        server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onMessage(WebSocket ws, String text) {
                if (text.contains("session.update")) {
                    peer.set(ws);
                    ws.send(UPDATED);
                }
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
        }));
        CountDownLatch exited = new CountDownLatch(1);
        AtomicReference<Intent> exitIntent = new AtomicReference<>();
        RealtimeChatSession session = provider().open(context(), new RealtimeChatSink() {
            @Override public void onComplete(String text, Intent intent, String asrText) {
                exitIntent.set(intent);
                exited.countDown();
            }
        });
        WebSocket ws = peer.get();
        assertNotNull(ws);
        ws.send("{\"type\":\"response.created\"}");
        ws.send("{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\","
                + "\"name\":\"exit_chat\",\"arguments\":\"{}\"}}");
        ws.send("{\"type\":\"response.done\"}");

        assertTrue(exited.await(2, TimeUnit.SECONDS));
        assertEquals("conversation", exitIntent.get().domain());
        assertEquals("exit_chat", exitIntent.get().intent());
        session.close();
    }

    private static final String UPDATED = "{\"type\":\"session.updated\"}";
    private static final String ERROR = "{\"type\":\"error\",\"error\":{\"message\":\"rejected\"}}";

    private CompletableFuture<WebSocket> peer() {
        CompletableFuture<WebSocket> update = new CompletableFuture<>();
        server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                ws.send("{\"type\":\"session.created\"}");
            }
            @Override public void onMessage(WebSocket ws, String text) {
                if (text.contains("session.update")) update.complete(ws);
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
        }));
        return update;
    }

    @Test
    void waitsForConfirmationAndReportsRuntimeFailureOnce() throws Exception {
        var update = peer();
        var provider = provider();
        AtomicInteger count = new AtomicInteger();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        var opening = CompletableFuture.supplyAsync(() -> provider.open(context(), new RealtimeChatSink() {
            @Override public void onSessionClosed(Throwable error) {
                count.incrementAndGet();
                failure.complete(error);
            }
        }));
        WebSocket ws = update.get(2, TimeUnit.SECONDS);
        assertFalse(opening.isDone());
        ws.send(UPDATED);
        try (var session = opening.get(2, TimeUnit.SECONDS)) {
            ws.send(ERROR);
            ws.send(ERROR);
            assertNotNull(failure.get(2, TimeUnit.SECONDS));
        }
        assertEquals(1, count.get());
    }

    @Test
    void rejectionAndPeerCloseBeforeConfirmationFailOpen() {
        var provider = provider();
        peer().thenAccept(ws -> ws.send(ERROR));
        assertThrows(IllegalStateException.class, () -> provider.open(context(), null));
        peer().thenAccept(ws -> ws.close(1000, "early"));
        assertThrows(IllegalStateException.class, () -> provider.open(context(), null));
    }

    @Test
    void noConfirmationTimesOut() {
        var update = peer();
        var failure = assertThrows(IllegalStateException.class, () -> provider().open(context(), null));
        assertTrue(update.isDone());
        assertTrue(failure.getMessage().contains("timeout"));
    }

    @Test
    void interruptionPreservesFlagAndFailsOpen() throws Exception {
        var update = peer();
        var provider = provider();
        var interrupted = new CompletableFuture<Boolean>();
        Thread thread = Thread.ofPlatform().start(() -> {
            try (var session = provider.open(context(), null)) {
                interrupted.complete(false);
            } catch (IllegalStateException expected) {
                interrupted.complete(Thread.currentThread().isInterrupted());
            }
        });
        update.get(2, TimeUnit.SECONDS);
        thread.interrupt();
        assertTrue(interrupted.get(2, TimeUnit.SECONDS));
    }

    @Test
    void interruptedAndLateToolsCannotExitAnotherResponse() throws Exception {
        var update = peer();
        update.thenAccept(ws -> ws.send(UPDATED));
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(2);
        try (var session = provider().open(context(), new RealtimeChatSink() {
            @Override public void onReplyText(String text, boolean last) { events.add(text + last); }
            @Override public void onChunk(byte[] pcm) { events.add("audio"); }
            @Override public void onComplete(String text, Intent intent, String asrText) {
                events.add(intent == null ? text : intent.intent());
                done.countDown();
            }
        })) {
            WebSocket ws = update.get();
            String tool = "{\"type\":\"response.output_item.done\",\"response_id\":\"old\","
                    + "\"item\":{\"type\":\"function_call\",\"name\":\"exit_chat\"}}";
            ws.send("{\"type\":\"response.created\",\"response\":{\"id\":\"old\"}}");
            ws.send(tool);
            ws.send("{\"type\":\"input_audio_buffer.speech_started\"}");
            ws.send("{\"type\":\"response.done\",\"response\":{\"id\":\"old\"}}");
            ws.send("{\"type\":\"response.created\",\"response\":{\"id\":\"new\"}}");
            ws.send(tool);
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"old\",\"delta\":\"AQI=\"}");
            ws.send("{\"type\":\"response.done\",\"response\":{\"id\":\"old\"}}");
            ws.send("{\"type\":\"response.audio_transcript.delta\",\"response_id\":\"new\",\"delta\":\"exit\"}");
            ws.send("{\"type\":\"response.audio_transcript.done\",\"response_id\":\"new\",\"transcript\":\"exit chat\"}");
            ws.send("{\"type\":\"response.done\",\"response\":{\"id\":\"new\"}}");
            ws.send("{\"type\":\"response.created\",\"response\":{\"id\":\"last\"}}");
            ws.send(tool.replace("old", "last"));
            ws.send("{\"type\":\"response.done\",\"response\":{\"id\":\"last\"}}");
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("exitfalse", "exit chattrue", "exit chat", "exit_chat"), events);
        }
    }

    private QwenOmniRealtimeChatProvider provider() {
        String template = server.url("/%s/%s").toString().replace("http://", "ws://");
        return new QwenOmniRealtimeChatProvider(new OkHttpClient(), "key", "workspace",
                QwenOmniRealtimeChatProvider.DEFAULT_MODEL, "Tina", () -> "chat prompt", template);
    }

    private SessionContext context() { return new SessionContext("s1", "zh-CN", java.util.Map.of()); }
}
