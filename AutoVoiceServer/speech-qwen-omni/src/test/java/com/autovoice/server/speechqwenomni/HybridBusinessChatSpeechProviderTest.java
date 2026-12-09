package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.navigation.NavigationDialogService;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineSpeechResult;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StreamingAsrProvider;
import com.autovoice.server.contracts.StreamingAsrSession;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HybridBusinessChatSpeechProviderTest {

    private static final SessionContext CTX = new SessionContext("s1", "zh-CN", Map.of());

    @Test void fallbackChatReceivesEnrichedLocationAndCancellationStopsPendingEnrichment() throws Exception {
        var pending = new CompletableFuture<SessionContext>();
        var observed = new java.util.concurrent.atomic.AtomicReference<SessionContext>();
        OnlineSpeechProvider chat = new OnlineSpeechProvider() {
            @Override public String id() { return "chat-location"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext context, String uid) {
                observed.set(context);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("聊天"), ""));
            }
        };
        try (var provider = new HybridBusinessChatSpeechProvider((pcm, context) -> HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE,
                (text, context) -> CompletableFuture.completedFuture(Reply.ofText("业务")), chat,
                new NavigationDialogService(), null, com.autovoice.server.contracts.TravelGuideProvider.NONE,
                ignored -> pending)) {
            provider.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, CTX, "enter").join();
            var result = provider.process(new byte[]{1}, CTX, "chat");
            assertFalse(result.isDone());
            org.junit.jupiter.api.Assertions.assertNull(observed.get());
            var enriched = CTX.withAttr("trusted-city", "北京市");
            pending.complete(enriched);
            result.get(1, TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.assertSame(enriched, observed.get());
        }
        var cancelled = new CompletableFuture<SessionContext>();
        try (var provider = new HybridBusinessChatSpeechProvider((pcm, context) -> "unused",
                (text, context) -> CompletableFuture.completedFuture(Reply.ofText("业务")), chat,
                new NavigationDialogService(), null, com.autovoice.server.contracts.TravelGuideProvider.NONE,
                ignored -> cancelled)) {
            provider.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, CTX, "enter").join();
            provider.process(new byte[]{1}, CTX, "cancel-chat").cancel(true);
            assertTrue(cancelled.isCancelled());
        }
    }

    @Test void allBusinessEntriesEnrichBeforeContinuationModelAndSecondaryPlanner() throws Exception {
        long now = System.currentTimeMillis();
        var location = com.autovoice.server.contracts.RequestLocation.parse(Map.of("version", 1,
                "latitude", 39.9, "longitude", 116.4, "coordinateSystem", "WGS84",
                "capturedAtEpochMs", now - 1_000, "ageMs", 1_000,
                "accuracyMeters", 25, "source", "live"), now);
        var original = com.autovoice.server.contracts.RequestLocation.attach(CTX, location);
        var enriched = com.autovoice.server.contracts.RequestLocation.attach(CTX, location.enriched(39.901, 116.405, "北京市"));
        var contexts = new java.util.concurrent.CopyOnWriteArrayList<SessionContext>();
        var pending = new java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<SessionContext>>();
        var dialog = new com.autovoice.server.contracts.NavigationDialog() {
            @Override public Reply remember(SessionContext context, Reply reply) { return reply; }
            @Override public boolean hasPending(SessionContext context) { return false; }
            @Override public java.util.Optional<Reply> resolve(SessionContext context, String text) {
                contexts.add(context);
                return java.util.Optional.empty();
            }
        };
        var travel = new com.autovoice.server.contracts.TravelGuideProvider() {
            @Override public Reply prepare(Reply reply, String text, SessionContext context, String uid, OnlineAudioSink sink) {
                contexts.add(context);
                return reply;
            }
        };
        StreamingAsrProvider asr = (context, sink) -> new StreamingAsrSession() {
            @Override public void append(byte[] pcm) { }
            @Override public CompletableFuture<String> finish() { return CompletableFuture.completedFuture("找博物馆"); }
            @Override public void cancel() { }
        };
        try (var provider = new HybridBusinessChatSpeechProvider(asr, (text, context) -> {
            contexts.add(context);
            return CompletableFuture.completedFuture(Reply.ofText("候选"));
        }, unusedChat(), dialog, null, travel, context -> {
            org.junit.jupiter.api.Assertions.assertSame(original, context);
            var future = new CompletableFuture<SessionContext>();
            pending.add(future);
            return future;
        })) {
            for (int entry = 0; entry < 3; entry++) {
                var result = switch (entry) {
                    case 0 -> provider.processText("找博物馆", original, "text");
                    case 1 -> provider.process(new byte[]{1}, original, "batch");
                    default -> provider.openStream(original, "stream", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP).finish();
                };
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (pending.size() <= entry && System.nanoTime() < deadline) Thread.sleep(5);
                assertEquals(entry + 1, pending.size());
                assertFalse(result.isDone());
                assertEquals(entry * 3, contexts.size());
                pending.get(entry).complete(enriched);
                result.get(2, TimeUnit.SECONDS);
            }
            assertEquals(9, contexts.size());
            contexts.forEach(context -> org.junit.jupiter.api.Assertions.assertSame(enriched, context));
        }
    }

    @Test
    void voiceAndTextPreserveNumberedCandidateSpeechAndSelectionIdentity() throws Exception {
        Reply candidates = com.autovoice.server.navigation.NavigationCandidateReplies.fromResolution("""
                {"destinations":[{"query":"万达广场","candidates":[
                  {"poiname":"万达广场东店","lat":30.1,"lon":120.1,"address":"中山路1号"},
                  {"poiname":"万达广场西店","lat":30.2,"lon":120.2,"address":"人民路8号"}]}]}
                """).orElseThrow();
        NavigationDialogService dialog = new NavigationDialogService();
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> "导航去万达广场",
                (text, ctx) -> CompletableFuture.completedFuture(candidates),
                unusedChat(), dialog);
        AtomicInteger audioEvents = new AtomicInteger();
        OnlineAudioSink sink = new OnlineAudioSink() {
            @Override public void onStart(int rate, int channels, String encoding) { audioEvents.incrementAndGet(); }
            @Override public void onChunk(byte[] pcm) { audioEvents.incrementAndGet(); }
            @Override public void onComplete(String text, com.autovoice.server.contracts.Intent intent) {
                audioEvents.incrementAndGet();
            }
            @Override public void onError(Throwable error) { throw new AssertionError(error); }
        };
        try {
            OnlineSpeechResult voice = provider.process(new byte[]{1}, CTX, "candidate-voice", sink,
                    OnlineAsrSink.NOOP).get(2, TimeUnit.SECONDS);
            OnlineSpeechResult text = provider.processText("导航去万达广场", CTX, "candidate-text", sink)
                    .get(2, TimeUnit.SECONDS);
            assertEquals("导航去万达广场", voice.asrText());
            assertEquals("", text.asrText());
            for (OnlineSpeechResult result : List.of(voice, text)) {
                Reply reply = result.reply();
                assertEquals("action", reply.kind());
                assertEquals("第1个，万达广场东店，中山路1号；第2个，万达广场西店，人民路8号。请说第几个或具体地址名称。",
                        reply.speakText());
                assertEquals("choose_destination", reply.intent().intent());
                assertFalse(((String) reply.intent().slots().get("selectionId").value()).isBlank());
                var offered = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                        (String) reply.intent().slots().get("candidates").value());
                assertEquals(2, offered.size());
                assertEquals("万达广场东店", offered.get(0).path("poiname").asText());
                assertEquals("万达广场西店", offered.get(1).path("poiname").asText());
                assertEquals(30.1, offered.get(0).path("lat").asDouble());
                assertEquals(120.2, offered.get(1).path("lon").asDouble());
                assertFalse(offered.get(0).path("candidateId").asText().isBlank());
                assertFalse(offered.get(1).path("candidateId").asText().isBlank());
            }
            // Business speech is synthesized by the client TTS request from speakText;
            // this route must not stream a separate generic/model audio response.
            assertEquals(0, audioEvents.get());
            assertFalse(dialog.hasPending(CTX), "preparing a choice must not execute or adopt it");
        } finally {
            provider.close();
        }
    }

    @Test
    void explicitTextUsesBusinessModelWithoutAsrOrS2s() throws Exception {
        AtomicInteger asrCalls = new AtomicInteger();
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> {
                    asrCalls.incrementAndGet();
                    throw new AssertionError("text input must not invoke ASR");
                },
                (text, ctx) -> {
                    llmCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(Reply.ofText("business:" + text));
                },
                new OnlineSpeechProvider() {
                    @Override public CompletableFuture<OnlineSpeechResult> process(
                            byte[] pcm, SessionContext ctx, String utteranceId) {
                        chatCalls.incrementAndGet();
                        return CompletableFuture.completedFuture(
                                new OnlineSpeechResult(Reply.ofText("chat"), ""));
                    }
                    @Override public String id() { return "test-chat"; }
                },
                new NavigationDialogService());

        OnlineSpeechResult result = provider.processText("导航去机场", CTX, "u-text")
                .get(1, TimeUnit.SECONDS);

        assertEquals("business:导航去机场", result.reply().text());
        assertEquals("", result.asrText());
        assertEquals(0, asrCalls.get());
        assertEquals(1, llmCalls.get());
        assertEquals(0, chatCalls.get());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> provider.processText(" ", CTX, "empty").get(1, TimeUnit.SECONDS));
    }

    @Test
    void explicitTextCannotBypassTheLockedRealtimeChatDomain() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> "unused",
                (text, ctx) -> {
                    llmCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(Reply.ofText(text));
                },
                unusedChat(), new NavigationDialogService());

        assertEquals("enter_chat", provider.processText("陪我聊会天", CTX, "enter")
                .get(1, TimeUnit.SECONDS).reply().intent().intent());
        assertTrue(provider.isChatting(CTX));
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> provider.processText("导航去机场", CTX, "locked").get(1, TimeUnit.SECONDS));
        assertEquals(0, llmCalls.get());
    }

    @Test
    void explicitTextCancellationPropagatesToTheBusinessModel() {
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<Reply> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled.set(true);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> "unused", (text, ctx) -> pending,
                unusedChat(), new NavigationDialogService());

        provider.processText("导航去机场", CTX, "u-cancel").cancel(true);

        assertTrue(cancelled.get());
    }

    @Test
    void defaultsToBusinessLlmAndKeepsS2sIdle() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = provider(
                List.of("导航去机场"), llmCalls, chatCalls);
        List<String> asrEvents = new ArrayList<>();

        OnlineSpeechResult result = provider.process(new byte[]{1}, CTX, "u1",
                OnlineAudioSink.NOOP, (text, isFinal) -> asrEvents.add(text))
                .get(2, TimeUnit.SECONDS);

        assertEquals("business:导航去机场", result.reply().text());
        assertEquals(List.of("导航去机场"), asrEvents);
        assertEquals(1, llmCalls.get());
        assertEquals(0, chatCalls.get());
        assertFalse(provider.isChatting(CTX));
    }

    @Test
    void businessCloudNluExitBypassesLlmAndS2s() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = provider(
                List.of("退出 当前 对话。"), llmCalls, chatCalls);

        OnlineSpeechResult result = turn(provider, "u-exit");

        assertEquals("conversation", result.reply().intent().domain());
        assertEquals("exit_dialogue", result.reply().intent().intent());
        assertEquals(0, llmCalls.get());
        assertEquals(0, chatCalls.get());
    }

    @Test
    void explicitPhraseEntersPersistentChatAndExitReturnsToBusiness() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = provider(List.of(
                "陪我聊会天", "导航去机场"), llmCalls, chatCalls);

        OnlineSpeechResult entered = turn(provider, "u1");
        assertEquals("enter_chat", entered.reply().intent().intent());
        assertTrue(provider.isChatting(CTX));
        assertEquals("chat", turn(provider, "u2").reply().text());
        assertEquals("exit_chat", turn(provider, "u3").reply().intent().intent());
        assertFalse(provider.isChatting(CTX));
        assertEquals("business:导航去机场", turn(provider, "u4").reply().text());
        assertEquals(2, chatCalls.get());
        assertEquals(1, llmCalls.get());
    }

    @Test
    void businessStreamingFinishUsesAsrDeadline() {
        AtomicBoolean cancelled = new AtomicBoolean();
        StreamingAsrProvider asr = new StreamingAsrProvider() {
            @Override public StreamingAsrSession start(SessionContext context, OnlineAsrSink sink) {
                return new StreamingAsrSession() {
                    @Override public void append(byte[] pcm16k) { }
                    @Override public CompletableFuture<String> finish() { return new CompletableFuture<>(); }
                    @Override public void cancel() { cancelled.set(true); }
                };
            }
            @Override public long finishTimeoutMs() { return 30; }
        };
        OnlineSpeechProvider unusedChat = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext context, String utteranceId) {
                return CompletableFuture.completedFuture(
                        new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public String id() { return "unused"; }
        };
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                asr, (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("unused")),
                unusedChat, new NavigationDialogService());

        var stream = provider.openStream(CTX, "u-timeout", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);

        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> stream.finish().get(1, TimeUnit.SECONDS));
        assertTrue(cancelled.get());
    }

    // ---------- D06c:sink 同步异常必须让轮次进入终态 ----------

    @Test
    void sinkSynchronousFailureStillTerminatesTurn() {
        com.autovoice.server.contracts.OnlineAsrSink throwing =
                new com.autovoice.server.contracts.OnlineAsrSink() {
                    @Override public void onTurnEstablished() {
                        throw new IllegalStateException("sink exploded");
                    }
                    @Override public void onResult(String text, boolean isFinal) { }
                };
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> "hello",
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                unusedChat(), new NavigationDialogService());

        java.util.concurrent.CompletionException error =
                org.junit.jupiter.api.Assertions.assertThrows(
                        java.util.concurrent.CompletionException.class,
                        () -> provider.process(new byte[]{1}, CTX, "u-sink",
                                OnlineAudioSink.NOOP, throwing).join());
        org.junit.jupiter.api.Assertions.assertTrue(
                error.getCause() instanceof IllegalStateException);
        org.junit.jupiter.api.Assertions.assertEquals("sink exploded", error.getCause().getMessage());
    }

    @Test
    void closeCascadesToOwnedChatProviderAndRejectsNewWork() {
        AtomicInteger closes = new AtomicInteger();
        class CloseableChat implements OnlineSpeechProvider, AutoCloseable {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext context, String utteranceId) {
                return CompletableFuture.completedFuture(
                        new OnlineSpeechResult(Reply.ofText("chat"), ""));
            }
            @Override public String id() { return "chat"; }
            @Override public void close() { closes.incrementAndGet(); }
        }
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> "hello", (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                new CloseableChat(), new NavigationDialogService());

        provider.close();
        provider.close();

        assertEquals(1, closes.get());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> provider.process(new byte[]{1}, CTX, "after-close")
                        .get(1, TimeUnit.SECONDS));
    }

    @Test
    void chatSessionCapacityEvictsOnlyOldestSession() throws Exception {
        HybridBusinessChatSpeechProvider provider = new HybridBusinessChatSpeechProvider(
                (pcm, ctx) -> HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE,
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                new OnlineSpeechProvider() {
                    @Override public CompletableFuture<OnlineSpeechResult> process(
                            byte[] pcm, SessionContext context, String utteranceId) {
                        return CompletableFuture.completedFuture(
                                new OnlineSpeechResult(Reply.ofText("chat"), ""));
                    }
                    @Override public String id() { return "chat"; }
                }, new NavigationDialogService());
        SessionContext first = new SessionContext("session-0000", "zh-CN", Map.of());
        SessionContext last = null;
        for (int i = 0; i <= 1_000; i++) {
            last = new SessionContext("session-" + String.format("%04d", i), "zh-CN", Map.of());
            provider.process(new byte[]{1}, last, "u-" + i).get(2, TimeUnit.SECONDS);
        }

        assertFalse(provider.isChatting(first));
        assertTrue(provider.isChatting(last));
        assertTrue(provider.isChatting(new SessionContext("session-0001", "zh-CN", Map.of())));
        provider.close();
    }

    /** D06c 测试:恒定未使用的闲聊后端。 */
    private static OnlineSpeechProvider unusedChat() {
        return new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext context, String utteranceId) {
                return CompletableFuture.completedFuture(
                        new OnlineSpeechResult(Reply.ofText("unused"), ""));
            }
            @Override public String id() { return "unused"; }
        };
    }

    private static OnlineSpeechResult turn(HybridBusinessChatSpeechProvider provider, String id)
            throws Exception {
        return provider.process(new byte[]{1}, CTX, id).get(2, TimeUnit.SECONDS);
    }

    private static HybridBusinessChatSpeechProvider provider(
            List<String> transcripts, AtomicInteger llmCalls, AtomicInteger chatCalls) {
        Queue<String> queue = new ArrayDeque<>(transcripts);
        AsrProvider asr = (pcm, ctx) -> queue.remove();
        LlmProvider llm = (text, ctx) -> {
            llmCalls.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("business:" + text));
        };
        OnlineSpeechProvider chat = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm16k, SessionContext context, String utteranceId) {
                chatCalls.incrementAndGet();
                if (chatCalls.get() == 2) {
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(
                            Reply.ofAction(com.autovoice.server.contracts.Intent.of(
                                    "1.0", "conversation", "exit_chat", Map.of(), 1.0,
                                    "test", null), "再见"), ""));
                }
                return CompletableFuture.completedFuture(
                        new OnlineSpeechResult(Reply.ofText("chat"), ""));
            }
            @Override public String id() { return "chat"; }
        };
        return new HybridBusinessChatSpeechProvider(asr, llm, chat, new NavigationDialogService());
    }
}
