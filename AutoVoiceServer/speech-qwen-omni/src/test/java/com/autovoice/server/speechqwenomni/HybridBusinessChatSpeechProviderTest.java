package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.businesscatalog.BusinessTurn;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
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

    @Test void injectedBusinessPortReceivesOriginalTurnAndScopedLifecycle() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var pending = new CompletableFuture<OnlineSpeechResult>();
        var business = new BusinessSpeechDelegate() {
            @Override public CompletableFuture<OnlineSpeechResult> completeBusinessText(
                    String text, SessionContext context, String id, String asrText, OnlineAudioSink sink) {
                org.junit.jupiter.api.Assertions.assertSame(CTX, context);
                org.junit.jupiter.api.Assertions.assertSame(OnlineAudioSink.NOOP, sink);
                events.add(id + "/" + text + "/" + asrText);
                return id.equals("pending") ? pending :
                        CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText(text), asrText));
            }
            @Override public void admitTravel(SessionContext context, String id) {
                org.junit.jupiter.api.Assertions.assertSame(CTX, context);
                events.add("admit/" + id);
            }
            @Override public void cancel(SessionContext context, String id) {
                org.junit.jupiter.api.Assertions.assertSame(CTX, context);
                events.add("cancel/" + id);
            }
        };
        try (var hybrid = new HybridBusinessChatSpeechProvider((pcm, ctx) -> "语音", business, unusedChat())) {
            hybrid.processText("文本", CTX, "text").join();
            turn(hybrid, "batch");
            hybrid.admitTravel(CTX, "text");
            hybrid.cancel(CTX, "batch");
            hybrid.processText("等待", CTX, "pending");
        }
        assertTrue(pending.isCancelled());
        assertEquals(List.of("text/文本/", "batch/语音/语音", "admit/text", "cancel/batch", "pending/等待/"), events);
    }

    @Test void businessTextAndFallbackAudioKeepOnlyTheirOwnFrozenTurn() throws Exception {
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var chat = new OnlineSpeechProvider() {
            @Override public String id() { return "chat-test"; }
            @Override public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                seen.add("audio-" + BusinessTurn.from(ctx).turnId());
                return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText("收到"), ""));
            }
        };
        try (var hybrid = HybridFixture.create((pcm, ctx) -> "业务", (text, ctx) -> {
            seen.add("text-" + BusinessTurn.from(ctx).turnId());
            return CompletableFuture.completedFuture(Reply.ofText("收到"));
        }, chat)) {
            var business = BusinessTurn.parse(Map.of("turnId", "t1", "history", List.of(),
                    "domains", Map.of("navigation", Map.of("status", "ACTIVE"))), "t1");
            var audio = BusinessTurn.parse(Map.of("turnId", "t2", "history", List.of(), "domains", Map.of()), "t2");
            hybrid.processText("还有几站", CTX.withAttr(BusinessTurn.FIELD, business), "t1").get(3, TimeUnit.SECONDS);
            hybrid.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, CTX, "enter").join();
            hybrid.process(new byte[]{1}, CTX.withAttr(BusinessTurn.FIELD, audio), "t2").get(3, TimeUnit.SECONDS);
            assertEquals(List.of("text-t1", "audio-t2"), seen);
            org.junit.jupiter.api.Assertions.assertNull(BusinessTurn.from(CTX));
        }
    }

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
        try (var provider = HybridFixture.create((pcm, context) -> HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE,
                (text, context) -> CompletableFuture.completedFuture(Reply.ofText("业务")), chat,
                (ignored, gate) -> pending)) {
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
        try (var provider = HybridFixture.create((pcm, context) -> "unused",
                (text, context) -> CompletableFuture.completedFuture(Reply.ofText("业务")), chat,
                (ignored, gate) -> cancelled)) {
            provider.processText(HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE, CTX, "enter").join();
            provider.process(new byte[]{1}, CTX, "cancel-chat").cancel(true);
            assertTrue(cancelled.isCancelled());
        }
    }

    @Test
    void explicitTextUsesBusinessModelWithoutAsrOrS2s() throws Exception {
        AtomicInteger asrCalls = new AtomicInteger();
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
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
                });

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
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                (pcm, ctx) -> "unused",
                (text, ctx) -> {
                    llmCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(Reply.ofText(text));
                },
                unusedChat());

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
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                (pcm, ctx) -> "unused", (text, ctx) -> pending,
                unusedChat());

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
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                asr, (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("unused")),
                unusedChat);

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
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                (pcm, ctx) -> "hello",
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                unusedChat());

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
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                (pcm, ctx) -> "hello", (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                new CloseableChat());

        provider.close();
        provider.close();

        assertEquals(1, closes.get());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> provider.process(new byte[]{1}, CTX, "after-close")
                        .get(1, TimeUnit.SECONDS));
    }

    @Test
    void chatSessionCapacityEvictsOnlyOldestSession() throws Exception {
        HybridBusinessChatSpeechProvider provider = HybridFixture.create(
                (pcm, ctx) -> HybridBusinessChatSpeechProvider.ENTER_CHAT_PHRASE,
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text)),
                new OnlineSpeechProvider() {
                    @Override public CompletableFuture<OnlineSpeechResult> process(
                            byte[] pcm, SessionContext context, String utteranceId) {
                        return CompletableFuture.completedFuture(
                                new OnlineSpeechResult(Reply.ofText("chat"), ""));
                    }
                    @Override public String id() { return "chat"; }
                });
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
        return HybridFixture.create(asr, llm, chat);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"beforeFinish", "close", "scoped", "stream", "result", "otherTurn"})
    void streamingFinalRespectsOperationLifetime(String cancellation) {
        var transcription = new CompletableFuture<String>();
        var calls = new AtomicInteger();
        var cancels = new AtomicInteger();
        StreamingAsrProvider asr = new StreamingAsrProvider() {
            @Override public StreamingAsrSession start(SessionContext context, OnlineAsrSink sink) {
                return new StreamingAsrSession() {
                    @Override public void append(byte[] pcm16k) { }
                    @Override public CompletableFuture<String> finish() { return transcription; }
                    @Override public void cancel() { cancels.incrementAndGet(); }
                };
            }
            @Override public long finishTimeoutMs() { return 10000; }
        };
        var hybrid = HybridFixture.create(asr, (text, ctx) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("ok"));
        }, unusedChat());
        var stream = hybrid.openStream(CTX, "u-c", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);
        try (hybrid) {
            if (cancellation.equals("beforeFinish")) hybrid.close();
            var result = stream.finish();
            switch (cancellation) {
                case "close" -> hybrid.close();
                case "scoped" -> hybrid.cancel(CTX, "u-c");
                case "stream" -> stream.cancel();
                case "result" -> result.cancel(true);
                case "otherTurn" -> hybrid.cancel(CTX, "other");
            }
            transcription.complete("导航去机场");
            if (cancellation.equals("otherTurn")) {
                result.orTimeout(3, TimeUnit.SECONDS).join();
                assertEquals(1, calls.get());
                assertEquals(0, cancels.get());
            } else {
                stream.cancel();
                assertTrue(result.isCancelled());
                assertEquals(0, calls.get());
                assertEquals(1, cancels.get());
            }
        }
    }
}
