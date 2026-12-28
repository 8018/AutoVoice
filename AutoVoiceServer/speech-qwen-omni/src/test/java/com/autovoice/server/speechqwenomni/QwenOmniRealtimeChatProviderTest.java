package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.CostLedger.Amount;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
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
import java.util.Map;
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
        assertFalse(update.path("session").has("max_tokens"));
        assertFalse(update.path("session").has("max_response_output_tokens"));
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

    private CompletableFuture<WebSocket> peer() { return peer(new AtomicReference<>()); }

    private CompletableFuture<WebSocket> peer(AtomicReference<String> sentUpdate) {
        CompletableFuture<WebSocket> update = new CompletableFuture<>();
        server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                ws.send("{\"type\":\"session.created\"}");
            }
            @Override public void onMessage(WebSocket ws, String text) {
                if (text.contains("session.update")) {
                    sentUpdate.set(text);
                    update.complete(ws);
                }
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "caption", "item-tool", "output-tool", "item-caption", "output-caption", "split-output", "part", "arguments",
            "split-part", "split-item", "split-text", "split-transcript", "split-delta", "split-independent",
            "blank-deltas", "blank-final", "long-parts", "masked-message", "masked-composite",
            "masked-part", "masked-field", "joined-messages", "question-suffix", "late-status", "split-status", "implicit-status"})
    void lateDenialDiscardsEarlierAudioAndResetsForNextResponse(String variant) throws Exception {
        var update = peer();
        update.thenAccept(ws -> ws.send(UPDATED));
        var events = new CopyOnWriteArrayList<String>();
        var done = new CountDownLatch(2);
        try (var session = provider().open(context(), new RealtimeChatSink() {
            public void onChunk(byte[] pcm) { events.add("pcm"); }
            public void onReplyText(String text, boolean last) { events.add(text); }
            public void onComplete(String text, Intent intent, String asr) {
                events.add(intent == null ? text : intent.intent());
                done.countDown();
            }
        })) {
            var ws = update.get();
            ws.send(created("a"));
            ws.send("{\"type\":\"response.audio_transcript.delta\",\"response_id\":\"a\",\"delta\":\"好的\"}");
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"a\",\"delta\":\"AQI=\"}");
            var tool = Map.of("type", "function_call", "name", "car_control");
            var part = Map.of("type", "audio", "transcript", "车窗已打开");
            var message = Map.of("type", "message", "content", List.of(part));
            var split = Map.of("type", "message", "content",
                    List.of(Map.of("text", "车窗已"), Map.of("text", "打开")));
            ws.send(JSON.writeValueAsString(Map.of("type", "response.audio_transcript.done", "response_id", "a",
                    "transcript", variant.equals("caption") ? "好的，车窗已打开" : "好的")));
            if (variant.startsWith("item-"))
                ws.send(JSON.writeValueAsString(Map.of("type", "response.output_item.done", "response_id", "a",
                        "item", variant.equals("item-tool") ? tool : message)));
            if (variant.equals("part"))
                ws.send(JSON.writeValueAsString(Map.of("type", "response.content_part.done", "response_id", "a", "part", part)));
            if (variant.equals("arguments"))
                ws.send(JSON.writeValueAsString(Map.of("type", "response.function_call_arguments.done", "response_id", "a",
                        "name", "car_control", "arguments", "{}")));
            if ((variant.startsWith("split-") && !variant.equals("split-output")) || variant.equals("long-parts")) {
                var fragments = switch (variant) {
                    case "long-parts" -> List.of(" ".repeat(65536), " ");
                    case "split-status" -> List.of("所有车窗均", "已关闭");
                    case "split-independent" -> List.of("未", "成功打开车窗");
                    default -> List.of("车窗已", "打开");
                };
                for (String value : fragments) {
                    var content = Map.of("type", "audio", "transcript", value);
                    var fragment = switch (variant) {
                        case "split-part", "split-independent", "long-parts" -> Map.of("type", "response.content_part.done", "part", content);
                        case "split-item" -> Map.of("type", "response.output_item.done", "item", Map.of("content", List.of(content)));
                        case "split-text", "split-status" -> Map.of("type", "response.text.done", "text", value);
                        case "split-transcript" -> Map.of("type", "response.audio_transcript.done", "transcript", value);
                        case "split-delta" -> Map.of("type", "response.text.delta", "delta", value);
                        default -> throw new AssertionError(variant);
                    };
                    var event = new java.util.HashMap<String, Object>(fragment);
                    event.put("response_id", "a");
                    ws.send(JSON.writeValueAsString(event));
                }
            }
            if (variant.equals("blank-deltas")) {
                for (int i = 0; i < 2; i++)
                    ws.send(JSON.writeValueAsString(Map.of("type", "response.audio_transcript.delta",
                            "response_id", "a", "delta", " ".repeat(32768))));
            }
            if (variant.equals("blank-final"))
                ws.send(JSON.writeValueAsString(Map.of("type", "response.audio_transcript.done", "response_id", "a",
                        "transcript", " ".repeat(65537))));
            var output = switch (variant) {
                case "output-tool" -> List.of(tool);
                case "output-caption" -> List.of(message);
                case "implicit-status" -> List.of(outputMessage("已为您打开了"));
                case "late-status" -> List.of(outputMessage("车窗现在已经打开了"));
                case "split-output" -> List.of(split);
                case "masked-message" -> List.of(outputMessage("未"), outputMessage("成功打开车窗"));
                case "masked-composite" -> List.of(outputMessage("未"), outputMessage("成功打开", "车窗"));
                case "masked-part" -> List.of(outputMessage("未", "成功打开车窗"));
                case "masked-field" -> List.of(Map.of("transcript", "未", "text", "成功打开车窗"));
                case "joined-messages" -> List.of(outputMessage("车窗已"), outputMessage("打开"));
                case "question-suffix" -> List.of(outputMessage("车窗已打开"), outputMessage("吗？"));
                default -> List.of();
            };
            ws.send(JSON.writeValueAsString(Map.of("type", "response.done",
                    "response", Map.of("id", "a", "status", "completed", "output", output))));
            ws.send(created("b"));
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"b\",\"delta\":\"AwQ=\"}");
            ws.send(done("b", "completed", "null"));
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("请再说一次需要的车辆操作", "pcm", ""), events);
        }
    }

    @Test void aQuestionSplitAcrossDeltasStillPlays() throws Exception {
        var update = peer();
        update.thenAccept(ws -> ws.send(UPDATED));
        var events = new CopyOnWriteArrayList<String>();
        var done = new CountDownLatch(1);
        try (var session = provider().open(context(), new RealtimeChatSink() {
            public void onChunk(byte[] pcm) { events.add("pcm"); }
            public void onComplete(String text, Intent intent, String asr) {
                events.add(text);
                done.countDown();
            }
        })) {
            var ws = update.get();
            ws.send(created("q"));
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"q\",\"delta\":\"AQI=\"}");
            for (var type : List.of("response.text.delta", "response.audio_transcript.delta"))
                for (var fragment : List.of("车窗已经打开", "了吗？"))
                    ws.send(JSON.writeValueAsString(Map.of("type", type, "response_id", "q", "delta", fragment)));
            ws.send(done("q", "completed", "null"));
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertEquals(List.of("pcm", "车窗已经打开了吗？"), events);
        }
    }

    private static Map<String, Object> outputMessage(String... parts) {
        return Map.of("type", "message", "content", java.util.Arrays.stream(parts)
                .map(text -> Map.of("type", "audio", "transcript", text)).toList());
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
            ws.send(JSON.writeValueAsString(Map.of("type", "response.content_part.done", "response_id", "old",
                    "part", Map.of("transcript", "车窗已"))));
            ws.send("{\"type\":\"input_audio_buffer.speech_started\"}");
            ws.send("{\"type\":\"response.done\",\"response\":{\"id\":\"old\"}}");
            ws.send("{\"type\":\"response.created\",\"response\":{\"id\":\"new\"}}");
            ws.send(tool);
            ws.send(JSON.writeValueAsString(Map.of("type", "response.content_part.done", "response_id", "new",
                    "part", Map.of("transcript", "打开"))));
            ws.send(JSON.writeValueAsString(Map.of("type", "response.text.done", "response_id", "new", "text", "车窗已")));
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

    private static final String USAGE = """
            {"input_tokens":7,"output_tokens":5,"total_tokens":12,
             "input_tokens_details":{"text_tokens":3,"audio_tokens":4},
             "output_tokens_details":{"text_tokens":2,"audio_tokens":3}}
            """;

    private static String created(String id) {
        return "{\"type\":\"response.created\",\"response\":{\"id\":\"" + id + "\"}}";
    }

    private static String done(String id, String status, String usage) {
        return "{\"type\":\"response.done\",\"response\":{\"id\":\"" + id
                + "\",\"status\":\"" + status + "\",\"usage\":" + usage + "}}";
    }

    @Test void interruptedAndDuplicateReceiptsSettleOriginalTicketsOnly() throws Exception {
        var sentUpdate = new AtomicReference<String>();
        var audio = new CopyOnWriteArrayList<byte[]>();
        var update = peer(sentUpdate);
        update.thenAccept(ws -> ws.send(UPDATED));
        var settled = new CopyOnWriteArrayList<Integer>();
        var amounts = new CopyOnWriteArrayList<Amount>();
        var count = new AtomicInteger();
        var complete = new CountDownLatch(1);
        try (var session = provider().open(context(), new RealtimeChatSink() {
            public boolean metered() { return true; }
            public AttemptTicket reserveResponse() {
                int index = count.incrementAndGet();
                return amount -> { settled.add(index); amounts.add((Amount) amount); };
            }
            public void onChunk(byte[] pcm) { audio.add(pcm); }
            public void onComplete(String text, Intent intent, String asr) { complete.countDown(); }
        })) {
            var config = JSON.readTree(sentUpdate.get()).required("session");
            assertEquals(JSON.getNodeFactory().numberNode(2048), config.required("max_tokens"));
            assertFalse(config.has("max_response_output_tokens"));
            var ws = update.get();
            ws.send(created("a"));
            ws.send("{\"type\":\"input_audio_buffer.speech_started\"}");
            ws.send(created("b"));
            ws.send(created("b"));
            ws.send(created("c"));
            ws.send(done("b", "cancelled", USAGE));
            ws.send(done("b", "cancelled", USAGE));
            ws.send(done("x", "completed", USAGE));
            ws.send(done("a", "cancelled", "null"));
            ws.send(done("a", "cancelled", USAGE));
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"a\",\"delta\":\"AQI=\"}");
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"c\",\"delta\":\"AwQ=\"}");
            ws.send(done("c", "completed", "null"));
            assertTrue(complete.await(2, TimeUnit.SECONDS));
            assertEquals(1, audio.size());
            assertArrayEquals(new byte[]{3, 4}, audio.getFirst());
            assertEquals(3, count.get());
            assertEquals(List.of(2, 1), settled);
            assertEquals(new Amount(1_370_000L, 3, 2, 4, 3, 0, 1), amounts.getFirst());
        }
    }

    @Test void blockedReservationDoesNotBlockLocalCloseAndQueuedReceiptsStillSettle() throws Exception {
        var update = peer();
        update.thenAccept(ws -> ws.send(UPDATED));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var settled = new CountDownLatch(1);
        var playback = new AtomicInteger();
        try (var session = provider().open(context(), new RealtimeChatSink() {
            public boolean metered() { return true; }
            public AttemptTicket reserveResponse() {
                entered.countDown();
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new IllegalStateException(); }
                return amount -> settled.countDown();
            }
            public void onComplete(String text, Intent intent, String asr) { playback.incrementAndGet(); }
        })) {
            var ws = update.get();
            ws.send(created("a"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            ws.send(done("a", "completed", USAGE));
            session.close();
            release.countDown();
            assertTrue(settled.await(2, TimeUnit.SECONDS));
            assertEquals(0, playback.get());
        } finally { release.countDown(); }
    }

    @Test void refusalStopsOutputAndClosesUpstream() throws Exception {
        var update = peer();
        update.thenAccept(ws -> ws.send(UPDATED));
        var closed = new CompletableFuture<Throwable>();
        var output = new AtomicInteger();
        try (var session = provider().open(context(), new RealtimeChatSink() {
            public boolean metered() { return true; }
            public AttemptTicket reserveResponse() { throw new StageGate.Revoked(); }
            public void onChunk(byte[] pcm) { output.incrementAndGet(); }
            public void onSessionClosed(Throwable error) { closed.complete(error); }
        })) {
            var ws = update.get();
            ws.send(created("a"));
            ws.send("{\"type\":\"response.audio.delta\",\"response_id\":\"a\",\"delta\":\"AQI=\"}");
            assertTrue(closed.get(2, TimeUnit.SECONDS) instanceof StageGate.Revoked);
            assertEquals(0, output.get());
        }
    }

    @Test void overrunSettlesUnclampedAndInvalidOrAmbiguousReceiptsStayHeld() throws Exception {
        var values = new CopyOnWriteArrayList<Amount>();
        var charges = new RealtimeChatCharges(new RealtimeChatSink() {
            public AttemptTicket reserveResponse() { return receipt -> values.add((Amount) receipt); }
        });
        charges.created("bad");
        charges.done("bad", JSON.readTree(USAGE.replace("12", "10")));
        charges.created("missing");
        charges.done("missing", JSON.readTree("{}"));
        charges.created("");
        charges.done("", JSON.readTree(USAGE));
        assertTrue(values.isEmpty());
        charges.created("over");
        var over = JSON.readTree(USAGE.replace("12", "6009").replace(":5,", ":6002,")
                .replace("audio_tokens\":3", "audio_tokens\":6000"));
        assertThrows(IllegalStateException.class, () -> charges.done("over", over));
        charges.done("over", over);
        assertEquals(List.of(new Amount(1_800_470_000L, 3, 2, 4, 6000, 0, 1)), values);
    }

    @Test void outputStopsBeforeUnboundedTranscriptOrAudio() {
        var charges = new RealtimeChatCharges(new RealtimeChatSink() {});
        charges.created("a");
        charges.created("b");
        var text = JSON.createObjectNode().put("delta", "a".repeat(4096));
        charges.delta("a", "response.audio_transcript.delta", text);
        assertThrows(IllegalStateException.class, () -> charges.delta("a", "response.audio_transcript.delta", text));
        var audio = JSON.createObjectNode().put("delta", "a".repeat(1_920_001));
        assertThrows(IllegalStateException.class, () -> charges.delta("b", "response.audio.delta", audio));
    }

    private QwenOmniRealtimeChatProvider provider() {
        String template = server.url("/%s/%s").toString().replace("http://", "ws://");
        return new QwenOmniRealtimeChatProvider(new OkHttpClient(), "key", "workspace",
                QwenOmniRealtimeChatProvider.DEFAULT_MODEL, "Tina", () -> "chat prompt", template);
    }

    private SessionContext context() { return new SessionContext("s1", "zh-CN", java.util.Map.of()); }
}
