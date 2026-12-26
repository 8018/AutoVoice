package com.autovoice.server.speechclassic;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.BusinessTurn;
import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ClassicOnlineSpeechProviderTest {

    @Test void successfulRecognitionSettlesOnceBeforeBusinessRouting() throws Exception {
        var receipts = new ArrayList<CostLedger.Amount>();
        var gate = new StageGate() {
            public boolean tryStart() { return true; }
            public AttemptTicket reserve(AttemptTicket.Reservation reservation) {
                var quote = (CostLedger.Quote) reservation;
                assertEquals(new CostLedger.Quote(CostLedger.Service.XFYUN_ASR, 20_000_000, 1), quote);
                return amount -> receipts.add((CostLedger.Amount) amount);
            }
        };
        var provider = new ClassicOnlineSpeechProvider((pcm, ctx) -> "测试", (text, ctx) -> {
            assertEquals(List.of(new CostLedger.Amount(20_000_000, 0, 0, 0, 0, 0, 1)), receipts);
            return CompletableFuture.completedFuture(Reply.ofText("ok"));
        });
        com.autovoice.server.businesscatalog.speech.OperationSink.StageSource sink = () -> gate;
        provider.process(new byte[320], new SessionContext("s","zh",Map.of()), "u", sink, OnlineAsrSink.NOOP)
                .get(2, TimeUnit.SECONDS);
        assertEquals(1, receipts.size());
    }

    @Test void textWaitsForEnrichmentAndCarriesTheSameSnapshotToTravelPlanner() throws Exception {
        var original = new SessionContext("s", "zh", Map.of());
        var enriched = original.withAttr("trusted-city", "北京市");
        var pending = new CompletableFuture<SessionContext>();
        var contexts = new ArrayList<SessionContext>();
        var travel = new com.autovoice.server.businesscatalog.TravelGuideProvider() {
            @Override public Reply prepare(Reply reply, String text, SessionContext context, String uid, OnlineAudioSink sink) {
                contexts.add(context);
                return reply;
            }
        };
        var provider = new ClassicOnlineSpeechProvider((pcm, context) -> "找博物馆", (text, context) -> {
            contexts.add(context);
            return CompletableFuture.completedFuture(Reply.ofText("候选"));
        }, travel, (ignored, gate) -> pending);
        var result = provider.processText("找博物馆", original, "u");
        assertFalse(result.isDone());
        assertTrue(contexts.isEmpty());
        pending.complete(enriched);
        result.get(1, TimeUnit.SECONDS);
        assertEquals(2, contexts.size());
        contexts.forEach(context -> assertSame(enriched, context));
    }

    @Test
    void explicitTextUsesBusinessPathWithoutInvokingAsr() throws Exception {
        AtomicBoolean asrCalled = new AtomicBoolean();
        SessionContext context = new SessionContext("s1", "zh-CN", Map.of());
        ClassicOnlineSpeechProvider provider = new ClassicOnlineSpeechProvider(
                (pcm, ctx) -> {
                    asrCalled.set(true);
                    throw new AssertionError("text input must not invoke ASR");
                },
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("business:" + text)));

        OnlineSpeechResult result = provider.processText("今天天气", context, "u-text")
                .get(1, TimeUnit.SECONDS);

        assertFalse(asrCalled.get());
        assertEquals("business:今天天气", result.reply().text());
        assertEquals("", result.asrText());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> provider.processText("  ", context, "empty").get(1, TimeUnit.SECONDS));
    }

    @Test
    void explicitTextCancellationPropagatesToBusinessRequest() {
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<Reply> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled.set(true);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        ClassicOnlineSpeechProvider provider = new ClassicOnlineSpeechProvider(
                (pcm, ctx) -> "unused", (text, ctx) -> pending);

        provider.processText("导航去机场", new SessionContext("s1", "zh-CN", Map.of()), "u-text")
                .cancel(true);

        assertTrue(cancelled.get());
    }

    @Test
    void asrEstablishesTurnIndependentlyBeforePublishingTranscript() throws Exception {
        List<String> events = new ArrayList<>();
        ClassicOnlineSpeechProvider provider = new ClassicOnlineSpeechProvider(
                (pcm, ctx) -> "今天天气",
                (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("晴天")));
        OnlineAsrSink sink = new OnlineAsrSink() {
            @Override public void onTurnEstablished() { events.add("established"); }
            @Override public void onResult(String text, boolean isFinal) {
                events.add("transcript:" + text + ":" + isFinal);
            }
        };

        provider.process(new byte[]{1}, new SessionContext("s1", "zh-CN", Map.of()), "u1",
                OnlineAudioSink.NOOP, sink).get(1, TimeUnit.SECONDS);

        assertEquals(List.of("established", "transcript:今天天气:true"), events);
    }

    @Test
    void cloudNluExitBypassesBusinessLlm() throws Exception {
        AtomicBoolean llmCalled = new AtomicBoolean();
        ClassicOnlineSpeechProvider provider = new ClassicOnlineSpeechProvider(
                (pcm, ctx) -> "退出当前对话。",
                (text, ctx) -> {
                    llmCalled.set(true);
                    return CompletableFuture.completedFuture(Reply.ofText("不应调用"));
                });

        OnlineSpeechResult result = provider.process(new byte[]{1},
                new SessionContext("s1", "zh-CN", Map.of()), "u-exit")
                .get(1, TimeUnit.SECONDS);

        assertFalse(llmCalled.get());
        assertEquals("conversation", result.reply().intent().domain());
        assertEquals("exit_dialogue", result.reply().intent().intent());
        assertEquals("退出当前对话。", result.asrText());
    }

    @Test
    void streamingFinishUsesProviderDeadlineAndReleasesSession() {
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
        ClassicOnlineSpeechProvider provider = new ClassicOnlineSpeechProvider(
                asr, (text, ctx) -> CompletableFuture.completedFuture(Reply.ofText("unused")));

        var stream = provider.openStream(new SessionContext("s1", "zh-CN", Map.of()),
                "u-timeout", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);

        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> stream.finish().get(1, TimeUnit.SECONDS));
        assertTrue(cancelled.get());
    }

    private ClassicOnlineSpeechProvider classic(String transcript, ChatEntryPolicy policy) {
        StreamingAsrProvider asr = (context, sink) -> new StreamingAsrSession() {
            public void append(byte[] pcm) {}
            public CompletableFuture<String> finish() { return CompletableFuture.completedFuture(transcript); }
            public void cancel() {}
        };
        return new ClassicOnlineSpeechProvider(asr,
                (text, context) -> CompletableFuture.completedFuture(Reply.ofText("business")),
                TravelGuideProvider.NONE, LocationContextEnricher.NONE, BusinessDialogue.NONE, policy);
    }

    @Test
    void onlyExactVoiceCommandsMayEnter() {
        var context = new SessionContext("s", "zh", Map.of());
        for (var policy : List.of(ChatEntryPolicy.ENABLED, ChatEntryPolicy.DISABLED)) {
            for (var text : List.of("进入闲聊", "进入闲聊模式", "陪我聊会天", "陪我聊会儿天",
                    "陪我聊天", "陪我聊聊天", "我们聊聊天吧", " 我们，聊 聊天吧！")) {
                var provider = classic(text, policy);
                var stream = provider.openStream(context, "a", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);
                for (var result : List.of(stream.finish().join(), provider.process(new byte[]{1}, context, "b").join())) {
                    assertEquals(text, result.asrText());
                    if (policy == ChatEntryPolicy.ENABLED) {
                        assertEquals("action", result.reply().kind());
                        assertEquals("conversation", result.reply().intent().domain());
                        assertEquals("enter_chat", result.reply().intent().intent());
                    } else {
                        assertTrue(result.reply().text().contains("未启用"));
                    }
                }
                var typed = provider.processText(text, context, "c").join().reply();
                assertTrue(typed.text().contains(policy == ChatEntryPolicy.ENABLED ? "语音" : "未启用"));
            }
            for (var text : List.of("不要进入闲聊", "怎么进入闲聊模式", "把‘进入闲聊模式’翻译成日语",
                    "用日语陪我聊天", "打开空调")) {
                var provider = classic(text, policy);
                var stream = provider.openStream(context, "a", OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);
                for (var result : List.of(stream.finish().join(), provider.process(new byte[]{1}, context, "b").join(),
                        provider.processText(text, context, "c").join())) {
                    assertEquals("business", result.reply().text(), text);
                }
            }
        }
    }

    @Test
    void entryDoesNotConsumeOutstandingChoicesOrConfirmation() {
        var provider = classic("进入闲聊", ChatEntryPolicy.ENABLED);
        var context = new SessionContext("s", "zh", Map.of());
        for (var pending : List.of(
                context.withAttr(NavigationTurns.INPUT, new NavigationTurns.Input("u",
                        new Reply.NavigationBase("task",1,"pick"), null)),
                context.withAttr(BusinessDialogue.ATTR_CONTEXT, new BusinessContext("task",1,"confirm")),
                context.withAttr(BusinessTurn.FIELD, new BusinessTurn("u","navigation",true,1,
                        Map.of("expectation","CONFIRM"),null,List.of())))) {
            assertTrue(provider.process(new byte[]{1}, pending, "u").join().reply().text().contains("完成或取消"));
            assertTrue(provider.processText("进入闲聊", pending, "u").join().reply().text().contains("完成或取消"));
        }
    }
}
