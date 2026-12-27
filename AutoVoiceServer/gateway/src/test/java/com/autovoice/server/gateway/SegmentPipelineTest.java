package com.autovoice.server.gateway;

import com.autovoice.server.arbitration.DecisionSink;
import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.contracts.asr.AsrException;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.arbitration.DecisionEntry;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流水线测试（双候选竞速 + TTS 解耦）：fake providers 全同步就绪
 * （completedFuture → arbiter 同步收敛），无需等待真实网络。
 * 决策事件经注入的 DecisionSink 收集断言。
 */
class SegmentPipelineTest {
    @Test void failedBufferedAudioCannotEscapeWhenOfflineLaterMisses() throws Exception {
        var offlineRaw=new CompletableFuture<Optional<String>>();
        var failedOnline=new CompletableFuture<OnlineSpeechResult>();
        var audioEvents=new CopyOnWriteArrayList<String>();
        OnlineSpeechProvider provider=new OnlineSpeechProvider(){
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm,SessionContext context,String uid){throw new AssertionError();}
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm,SessionContext context,String uid,OnlineAudioSink audio){
                audio.onStart(24000,1,"pcm_s16le");audio.onChunk(new byte[]{1,2});return failedOnline;
            }
            public String id(){return "failure-test";}
        };
        var pipeline=new SegmentPipeline(provider,arbiter(),(turnId, input, context) -> offlineRaw.thenApply(raw -> Optional.empty()), sink,recorder);
        var audio=new OnlineAudioSink(){
            public void onStart(int rate,int channels,String encoding){audioEvents.add("start");}
            public void onChunk(byte[] pcm){audioEvents.add("chunk");}
        };
        var result=CompletableFuture.supplyAsync(()->pipeline.handleSegment(PCM,CTX,"buffered-failure","buffered",audio));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        while(failedOnline.getNumberOfDependents()==0&&System.nanoTime()<deadline)Thread.sleep(1);
        assertTrue(failedOnline.getNumberOfDependents()>0);
        failedOnline.completeExceptionally(new IllegalStateException("terminal failure"));
        offlineRaw.complete(Optional.empty());
        var reply=result.get(1,TimeUnit.SECONDS);
        assertTrue(audioEvents.isEmpty(),"failed buffered audio must not be released");
        assertFalse(reply.streamed(),"normal fallback must not be suppressed");
        assertEquals("网络开小差了，请稍后再试",reply.text());
    }

    static final long SAFETY = 1000;
    static final long GRACE = 200;
    static final long ASR_FAIL_WAIT = 100;
    static final byte[] PCM = {0x01, 0x02, 0x03, 0x04};
    static final SessionContext CTX = new SessionContext("s1", "zh-CN", Map.of());

    final List<DecisionEntry> log = new ArrayList<>();
    final DecisionSink sink = log::add;
    final ScheduledExecutorService sched = Executors.newScheduledThreadPool(4);
    // 仲裁 telemetry 可能来自调用线程和 scheduler，测试收集器必须支持并发写。
    final List<TelemetryEvent> events = new CopyOnWriteArrayList<>();
    final TelemetryRecorder recorder = (utt, e) -> events.add(e);

    @AfterEach
    void shutdownScheduler() {
        sched.shutdownNow();
    }

    RaceArbiter arbiter() {
        // B3：与装配层（VoiceGatewayHandler）相同的接线——仲裁事件 → telemetry 插桩
        return new RaceArbiter(SAFETY, GRACE, sched, sink,
                (uid, e) -> SegmentPipeline.recordArbiterEvent(recorder, uid, e));
    }

    static AsrProvider asr(String text) {
        return (pcm, ctx) -> text;
    }

    static AsrProvider asrFails() {
        return (pcm, ctx) -> {
            throw new AsrException("asr down");
        };
    }

    static LlmProvider llmAction() {
        return (t, ctx) -> {
            ActionPolicy.forRequest(t, ctx, com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
            return CompletableFuture.completedFuture(Reply.ofAction(windowIntent(), "好的，车窗已打开"));
        };
    }

    static LlmProvider llmText(String text) {
        return (t, ctx) -> CompletableFuture.completedFuture(Reply.ofText(text));
    }

    static LlmProvider llmError() {
        return (t, ctx) -> CompletableFuture.failedFuture(new RuntimeException("llm down"));
    }

    static Intent windowIntent() {
        return Intent.of("1.0", "window", "power_on", Map.of(), 0.95, "test", null);
    }

    static OnlineSpeechProvider online(CompletableFuture<OnlineSpeechResult> result) {
        return new OnlineSpeechProvider() {
            @Override
            public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm16k, SessionContext context, String utteranceId) {
                return result;
            }

            @Override
            public String id() {
                return "test-s2s";
            }
        };
    }

    /** 模拟 NLU 返回优先候选。 */
    static TurnRecognizer offline(String text) {
        return (turnId, input, context) -> java.util.concurrent.CompletableFuture.completedFuture(
                java.util.Optional.of(new com.autovoice.server.contracts.NluHit(input,
                    com.autovoice.server.contracts.Intent.of("1.0", "climate", "power_on", java.util.Map.of(), 1.0, "rexuninlu", null))));
    }

    static TurnRecognizer offlineMiss() {
        return TurnRecognizer.NONE;
    }

    SegmentPipeline pipeline(AsrProvider asr, TurnRecognizer offline) {
        return new SegmentPipeline(new ClassicOnlineSpeechProvider(asr, llmAction()), arbiter(),
                offline, sink, recorder);
    }

    // ------------------------------------------------------------ 竞速收敛

    @Test
    void singleAsrFinalStartsBothBranchesBeforeEitherCompletes() throws Exception {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var llmText = new CompletableFuture<String>();
        var nluText = new CompletableFuture<String>();
        var nluReply = new CompletableFuture<Optional<com.autovoice.server.contracts.NluHit>>();
        var llmReply = new CompletableFuture<Reply>();
        var online = new ClassicOnlineSpeechProvider((pcm, ctx) -> {
            count.incrementAndGet();
            return "副驾调到24度";
        }, (text, ctx) -> {
            llmText.complete(text);
            return llmReply;
        });
        var pipeline = new SegmentPipeline(online, arbiter(), (turnId, text, turnContext) -> {
            nluText.complete(text);
            return nluReply;
        }, sink, recorder);
        var result = CompletableFuture.supplyAsync(() -> pipeline.handleSegment(PCM, CTX, "parallel"));
        assertEquals("副驾调到24度", llmText.get(1, TimeUnit.SECONDS));
        assertEquals(llmText.join(), nluText.get(1, TimeUnit.SECONDS));
        assertEquals(1, count.get());
        assertFalse(result.isDone());
        var intent = Intent.of("1.0", "climate", "apply", Map.of("actions", SlotValue.stringValue(
                "[{\"op\":\"temperature\",\"value\":24,\"zone\":\"passenger\"}]")), .9, "rexuninlu", null);
        nluReply.complete(Optional.of(new com.autovoice.server.contracts.NluHit(nluText.join(), intent)));
        assertEquals(intent, result.get(1, TimeUnit.SECONDS).intent());
        llmReply.complete(Reply.ofText("late"));
        assertEquals(1, log.size());
    }

    @Test
    void offlineHitWinsOverLlm() {
        // 离线命中（"打开空调" → RexUniNLU climate/power_on）→ nlu_won，无 TTS、无音频
        SegmentPipeline p = pipeline(asr("把空调调到二十四度"), offline("打开空调"));
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("nlu_won", log.get(0).reason());
        assertEquals("nlu-traditional", log.get(0).route());
        assertEquals("action", replyKind(r));
        assertNotNull(r.intent());
        assertEquals("climate", r.intent().domain());
        assertEquals("power_on", r.intent().intent());
        assertEquals("把空调调到二十四度", r.asrText(), "NLU 使用共享 ASR 原文");
        assertEquals("好的，空调已打开", r.speakText());
        assertEquals(1, log.size());
    }

    @Test void bothBusinessBackendsCheckCurrentVoiceAndTextEvenForAnAlternateModel() throws Exception {
        for (String text : List.of("打开空调。", "关窗", "打开车窗。", "开窗", "不要开窗", "“开窗”")) {
            var classic = new ClassicOnlineSpeechProvider(asr(text), llmAction());
            try (var hybrid = new HybridBusinessChatSpeechProvider(asr(text),
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText),
                    online(CompletableFuture.failedFuture(new AssertionError("unexpected chat"))))) {
                boolean authorized = "打开车窗。".equals(text) || "开窗".equals(text);
                for (var result : List.of(classic.process(PCM, CTX, "classic").get(2, TimeUnit.SECONDS),
                        hybrid.process(PCM, CTX, "hybrid").get(2, TimeUnit.SECONDS),
                        classic.processText(text, CTX, "classic-text").get(2, TimeUnit.SECONDS),
                        hybrid.processText(text, CTX, "hybrid-text").get(2, TimeUnit.SECONDS))) {
                    assertEquals(authorized, result.reply().intent() != null, text);
                    assertEquals(authorized, result.reply().speakText().contains("已打开"), text);
                }
            }
        }
    }

    @Test void benignFirstFrameCannotReleaseUnverifiedSpeechOrActions() {
        for (String receipt : List.of("好的，车窗已打开", "车窗都已打开", "车窗全部已经关闭", "车窗已被打开", "车窗都已经被打开了",
                "车窗现已关闭", "所有车窗均已关闭", "车窗现在已经打开了", "车窗没有打开，但已经关闭了", "已经为您打开了")) {
            verifyBlockedReceipt(receipt);
        }
    }

    private void verifyBlockedReceipt(String receipt) {
        for (boolean action : List.of(true, false)) {
            var events = new ArrayList<String>();
            var streaming = new OnlineSpeechProvider() {
                public String id() { return "test"; }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                    throw new AssertionError("expected stream");
                }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id,
                        OnlineAudioSink out, OnlineAsrSink asr) {
                    asr.onResult("不要开窗", true);
                    out.onStart(24000, 1, "pcm_s16le");
                    out.onReplyText("好的", false);
                    out.onChunk(new byte[]{1, 2});
                    out.onReplyText(receipt, true);
                    out.onComplete(receipt, action ? windowIntent() : null, "开窗");
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(
                            Reply.ofAudio("audio/wav", PCM, receipt, action ? windowIntent() : null), "开窗"));
                }
            };
            var pipeline = new SegmentPipeline(streaming, arbiter(), offlineMiss(), sink, recorder);
            var result = pipeline.handleSegment(PCM, CTX, "turn", "seg", new OnlineAudioSink() {
                public void onChunk(byte[] data) { events.add("pcm"); }
                public void onReplyText(String text, boolean last) { events.add(text); }
                public void onComplete(String text, Intent intent, String transcript) {
                    if (intent != null || text.contains("车窗")) events.add("action");
                }
            });
            assertEquals(List.of(), events);
            assertNull(result.intent());
            assertNull(result.audio());
            assertEquals("请再说一次需要的车辆操作", result.speakText());
        }
    }

    @Test void anUnrelatedFinalCannotOverwriteSplitOrImplicitStreamReceipts() {
        for (var fragments : List.of(List.of("车窗", "均已关闭"), List.of("已为您关闭了"), List.of("好的"))) {
            var streaming = new OnlineSpeechProvider() {
                public String id() { return "test"; }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                    throw new AssertionError("expected stream");
                }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id,
                        OnlineAudioSink out, OnlineAsrSink asr) {
                    out.onStart(24000, 1, "pcm_s16le");
                    out.onChunk(new byte[]{1, 2});
                    fragments.forEach(part -> out.onReplyText(part, false));
                    out.onReplyText("晴天", true);
                    out.onComplete("晴天", null);
                    if (fragments.equals(List.of("好的"))) {
                        asr.onResult("开窗", true);
                        ActionPolicy.forRequest("开窗", ctx, com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
                        return CompletableFuture.completedFuture(new OnlineSpeechResult(
                                Reply.ofAction(windowIntent(), "车窗已打开"), "开窗"));
                    }
                    asr.onResult("不要开窗", true);
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(
                            Reply.ofAudio("audio/wav", PCM, "晴天", null), ""));
                }
            };
            var events = new ArrayList<String>();
            var pipeline = new SegmentPipeline(streaming, arbiter(), offlineMiss(), sink, recorder);
            var result = pipeline.handleSegment(PCM, CTX, "turn", "seg", new OnlineAudioSink() {
                public void onChunk(byte[] data) { events.add("pcm"); }
                public void onReplyText(String text, boolean last) { events.add(text); }
                public void onComplete(String text, Intent intent) { events.add(text); }
            });
            assertEquals(List.of(ActionPolicy.CLARIFICATION), events);
            assertEquals(ActionPolicy.CLARIFICATION, result.speakText());
            assertNull(result.audio());
        }
    }

    @Test void alternateProvidersCannotRegrantMissingToolsForTextOrIndependentAsr() {
        var provider = new OnlineSpeechProvider() {
            public String id() { return "alternate"; }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                if (!"missing".equals(id))
                    ActionPolicy.forRequest("开窗", ctx, com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
                if ("revoked".equals(id)) ActionPolicy.forRequest("开窗", ctx, List.of());
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAction(windowIntent(), "车窗已打开"), "开窗"));
            }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id,
                    OnlineAudioSink out, OnlineAsrSink asr) {
                asr.onResult("开窗", true);
                return process(pcm, ctx, id);
            }
        };
        var pipeline = new SegmentPipeline(provider, arbiter(), offlineMiss(), sink, recorder);
        var endpoint = new GatewayTextEndpoint((text, ctx, id) -> provider.process(PCM, ctx, id));
        int actions = 0;
        for (String id : List.of("allowed", "revoked", "missing", "fresh")) {
            var request = new GatewayTextEndpoint.TextRequest("r", id, "s", "开窗");
            for (var result : List.of(pipeline.handleSegment(PCM, CTX, id),
                    endpoint.process(request, CTX, new CompletableFuture<>()))) {
                boolean allowed = "allowed".equals(id) || "fresh".equals(id);
                assertEquals(allowed, result.intent() != null);
                assertEquals(allowed, result.speakText().contains("已打开"));
                if (result.intent() != null) actions++;
            }
        }
        assertEquals(4, actions);
    }

    @Test void audioCompletionCannotSmuggleWindowBeforeTheFinalReply() {
        for (boolean withTranscript : List.of(true, false)) {
            var streaming = new OnlineSpeechProvider() {
                public String id() { return "test"; }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id) {
                    throw new AssertionError("expected stream");
                }
                public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext ctx, String id,
                        OnlineAudioSink out, OnlineAsrSink asr) {
                    asr.onResult("打开空调。", true);
                    out.onStart(24000, 1, "pcm_s16le");
                    if (withTranscript) out.onComplete("车窗已打开", windowIntent(), "打开车窗");
                    else out.onComplete("车窗已打开", windowIntent());
                    return CompletableFuture.completedFuture(new OnlineSpeechResult(
                            Reply.ofAudio("audio/wav", PCM, "好的", null), "打开空调。"));
                }
            };
            var events = new ArrayList<String>();
            var pipeline = new SegmentPipeline(streaming, arbiter(), offlineMiss(), sink, recorder);
            var result = pipeline.handleSegment(PCM, CTX, "turn", "seg", new OnlineAudioSink() {
                public void onComplete(String text, Intent intent, String transcript) {
                    assertNull(intent);
                    assertFalse(text.contains("已打开"));
                    assertFalse(transcript.contains("车窗"));
                    events.add("end");
                }
            });
            assertTrue(result.streamed());
            assertEquals(List.of("end"), events);
        }
    }

    @Test void failedTranscriptCannotAuthorizeWindowOrSuppressUnrelatedReplies() {
        for (var reply : List.of(Reply.ofAction(windowIntent(), "车窗已打开"), Reply.ofText("晴天"))) {
            var candidate = CompletableFuture.completedFuture(new OnlineSpeechResult(reply, "打开车窗"));
            var pipeline = new SegmentPipeline(online(candidate), arbiter(), offlineMiss(), sink, recorder);
            var result = pipeline.handleSegment(PCM, CTX, "turn", "seg", OnlineAudioSink.NOOP,
                    OnlineAsrSink.NOOP, candidate, null, CompletableFuture.failedFuture(new AsrException("failed")));
            assertNull(result.intent());
            if (reply.intent() == null) assertEquals("晴天", result.text());
            else assertFalse(result.speakText().contains("车窗"));
        }
    }

    @Test void windowReplyNeedsIndependentFinalAsrEvenIfNluTimesOutOrMisses() {
        for (var input : List.of("打开空调。", "关闭车窗", "不许打开车窗", "")) {
            for (var reply : List.of(Reply.ofAction(windowIntent(), "车窗已打开"),
                    Reply.ofAudio("audio/wav", PCM, "车窗已打开", windowIntent()))) {
                var candidate = CompletableFuture.completedFuture(new OnlineSpeechResult(reply, "打开车窗"));
                TurnRecognizer nlu = (turnId, text, context) -> "打开空调。".equals(text)
                        ? new CompletableFuture<>() : CompletableFuture.completedFuture(Optional.empty());
                var pipeline = new SegmentPipeline(online(candidate), arbiter(), nlu, sink, recorder);
                var result = pipeline.handleSegment(PCM, CTX, "turn", "seg", OnlineAudioSink.NOOP,
                        OnlineAsrSink.NOOP, candidate, null, input.isEmpty() ? new CompletableFuture<>()
                                : CompletableFuture.completedFuture(input));
                assertEquals(input, result.asrText());
                assertNull(result.intent(), input);
                assertNull(result.audio(), input);
                assertFalse(result.speakText().contains("已打开"), input);
            }
        }
    }

    @Test
    void offlineMissLlmActionWins() {
        // 离线未命中 + LLM 车控 → llm_reply；asrText = ASR 文本
        SegmentPipeline p = pipeline(asr("打开车窗"), offlineMiss());
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("llm_reply", log.get(0).reason());
        assertNotNull(r.intent());
        assertEquals("power_on", r.intent().intent());
        assertEquals("打开车窗", r.asrText());
        assertEquals("好的，车窗已打开", r.speakText());
        assertEquals(1, log.size());
    }

    @Test
    void offlineMissLlmTextReply() {
        // 离线未命中 + LLM 闲聊 → kind=text 且 text 与 speakText 同带（端侧 parseReply 强读 text）
        SegmentPipeline p = new SegmentPipeline(
                new ClassicOnlineSpeechProvider(asr("今天天气怎么样"), llmText("今天天气不错")),
                arbiter(), offlineMiss(), sink, recorder);
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("text", replyKind(r));
        assertEquals("今天天气不错", r.text());
        assertEquals("今天天气不错", r.speakText());
        assertNull(r.intent());
        assertEquals("今天天气怎么样", r.asrText());
        assertEquals("llm_reply", log.get(0).reason());
    }

    @Test
    void offlineMissReleasesS2sAudioCandidate() {
        byte[] wav = {'R', 'I', 'F', 'F', 1, 2};
        OnlineSpeechProvider s2s = online(
                CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAudio("audio/wav", wav, "好的", null), "")));
        SegmentPipeline p = new SegmentPipeline(s2s, arbiter(), offlineMiss(), sink, recorder);

        SegmentPipeline.SegmentResult result = p.handleSegment(PCM, CTX, "u-s2s");

        assertEquals("audio/wav", result.mime());
        assertEquals("好的", result.speakText());
        assertTrue(java.util.Arrays.equals(wav, result.audio()));
        assertEquals("llm_reply", log.get(0).reason());
    }

    @Test
    void cloudOfflineHitInterceptsWithoutCancellingS2sCandidate() {
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled.set(true);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        SegmentPipeline p = new SegmentPipeline(online(pending), arbiter(), offline("打开空调"), sink, recorder);

        SegmentPipeline.SegmentResult result = p.handleSegment(PCM, CTX, "u-s2s-cancel", "seg",
                OnlineAudioSink.NOOP, com.autovoice.server.contracts.OnlineAsrSink.NOOP, pending,
                null, CompletableFuture.completedFuture("打开空调"));

        assertEquals("power_on", result.intent().intent());
        assertFalse(cancelled.get(), "云端空调离线命中后只拦截 S2S 输出，不取消候选");
    }

    @Test
    void safetyTimeoutInterceptsProviderAndAbortsStartedAudioStream() {
        AtomicBoolean futureCancelled = new AtomicBoolean();
        AtomicBoolean providerCancelled = new AtomicBoolean();
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt) {
                futureCancelled.set(true);
                return super.cancel(interrupt);
            }
        };
        OnlineSpeechProvider streaming = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) { return pending; }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid, OnlineAudioSink audio, com.autovoice.server.contracts.OnlineAsrSink asr) {
                asr.onResult("你好", true);
                audio.onStart(24_000, 1, "pcm_s16le");
                audio.onChunk(new byte[]{1, 2});
                return pending;
            }
            @Override public void cancel(String uid) { providerCancelled.set(true); }
            @Override public String id() { return "hung-stream"; }
        };
        RaceArbiter quickTimeout = new RaceArbiter(30, GRACE, sched, sink,
                (uid, event) -> SegmentPipeline.recordArbiterEvent(recorder, uid, event));
        AtomicBoolean streamError = new AtomicBoolean();
        SegmentPipeline p = new SegmentPipeline(streaming, quickTimeout, offlineMiss(), sink, recorder);

        SegmentPipeline.SegmentResult result = p.handleSegment(PCM, CTX, "u-timeout", "seg-timeout",
                new OnlineAudioSink() {
                    @Override public void onError(Throwable error) { streamError.set(true); }
                });

        assertEquals("safety_timeout", log.get(0).reason());
        assertTrue(result.streamed(), "已开始的流由 error 收口，不应再发送第二个普通 reply");
        assertFalse(providerCancelled.get(), "超时只关闭结果闸门，不取消 provider");
        assertFalse(futureCancelled.get(), "超时不取消 provider future");
        assertTrue(streamError.get(), "已下发 audio_reply_start 后必须显式结束客户端流");
    }

    @Test
    void s2sChunksStayBehindCloudGateUntilOfflineMissIsKnown() throws Exception {
        CompletableFuture<Optional<String>> offlineRaw = new CompletableFuture<>();
        TurnRecognizer delayedOffline = (turnId, input, context) -> offlineRaw.thenApply(raw -> Optional.empty());
        List<String> audioEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
        OnlineSpeechProvider streaming = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("stream overload expected");
            }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid, OnlineAudioSink sink) {
                sink.onStart(24_000, 1, "pcm_s16le");
                sink.onChunk(new byte[]{1, 2});
                sink.onComplete("ok", null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAudio("audio/wav", new byte[]{1}, "ok", null), "你好"));
            }
            @Override public String id() { return "stream-test"; }
        };
        SegmentPipeline p = new SegmentPipeline(streaming, arbiter(), delayedOffline, sink, recorder);
        OnlineAudioSink downstream = new OnlineAudioSink() {
            @Override public void onStart(int rate, int channels, String encoding) { audioEvents.add("start"); }
            @Override public void onChunk(byte[] pcm) { audioEvents.add("chunk"); }
            @Override public void onComplete(String text, Intent intent) { audioEvents.add("end"); }
        };

        CompletableFuture<SegmentPipeline.SegmentResult> result = CompletableFuture.supplyAsync(
                () -> p.handleSegment(PCM, CTX, "u-gate", "seg-gate", downstream));
        Thread.sleep(30);
        assertTrue(audioEvents.isEmpty(), "离线仍 pending 时不得越过云端仲裁门");
        offlineRaw.complete(Optional.empty());

        assertTrue(result.get(1, java.util.concurrent.TimeUnit.SECONDS).streamed());
        assertEquals(List.of("start", "chunk", "end"), audioEvents);
    }

    @Test
    void s2sChunksReleaseWhenCloudArbiterGraceExpires() {
        CompletableFuture<Optional<String>> offlineRaw = new CompletableFuture<>();
        TurnRecognizer delayedOffline = (turnId, input, context) -> offlineRaw.thenApply(raw -> Optional.empty());
        List<String> audioEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
        OnlineSpeechProvider streaming = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("stream overload expected");
            }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid, OnlineAudioSink audio, com.autovoice.server.contracts.OnlineAsrSink asr) {
                asr.onResult("你好", true);
                audio.onStart(24_000, 1, "pcm_s16le");
                audio.onChunk(new byte[]{3, 4});
                audio.onComplete("ok", null);
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAudio("audio/wav", new byte[]{1}, "ok", null), "你好"));
            }
            @Override public String id() { return "stream-test"; }
        };
        RaceArbiter shortGrace = new RaceArbiter(SAFETY, 20, sched, sink,
                (uid, event) -> SegmentPipeline.recordArbiterEvent(recorder, uid, event));
        SegmentPipeline p = new SegmentPipeline(streaming, shortGrace, delayedOffline, sink, recorder);
        OnlineAudioSink downstream = new OnlineAudioSink() {
            @Override public void onStart(int rate, int channels, String encoding) { audioEvents.add("start"); }
            @Override public void onChunk(byte[] pcm) { audioEvents.add("chunk"); }
            @Override public void onComplete(String text, Intent intent) { audioEvents.add("end"); }
        };

        SegmentPipeline.SegmentResult result = p.handleSegment(
                PCM, CTX, "u-grace", "seg-grace", downstream);

        assertTrue(result.streamed());
        assertEquals("llm_reply", log.get(0).reason());
        assertEquals(List.of("start", "chunk", "end"), audioEvents);
    }

    @Test
    void llmErrorEndsPendingWaitWithoutSafetyTimeout() {
        // 已失败的异步候选不再等完整 safety 预算。
        SegmentPipeline p = new SegmentPipeline(new ClassicOnlineSpeechProvider(asr("x"), llmError()),
                arbiter(), offlineMiss(), sink, recorder);
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("online_failed", log.get(0).reason());
        assertEquals("网络开小差了，请稍后再试", r.speakText());
        assertNull(r.intent());
    }

    // ------------------------------------------------------------ 会话层撤销输出（不进入仲裁器）

    @Test
    void isolatedArbitrationTimeoutAndStopWaitingPreserveSharedConsumer() throws Exception {
        for (boolean stop : List.of(false,true)) {
            var operations = new GatewayConnection.Operations();
            var permit = new TurnOutputPermit("u","seg");
            new GatewayConnection.Owner(CTX,permit,null,operations);
            var entered = new CompletableFuture<StageGate>();
            var model = new CompletableFuture<Reply>();
            var consumer = model.thenApply(Reply::text);
            var provider = new ClassicOnlineSpeechProvider((pcm,ctx) -> "你好",new LlmProvider() {
                public CompletableFuture<Reply> chat(String input, SessionContext ctx) {
                    throw new AssertionError("missing gate");
                }
                public CompletableFuture<Reply> chat(String input, SessionContext ctx, String id, StageGate gate) {
                    entered.complete(gate);
                    return model;
                }
            });
            var arbiter = new RaceArbiter(stop ? 5000 : 100, GRACE, sched, sink,
                    (uid,event) -> SegmentPipeline.recordArbiterEvent(recorder,uid,event));
            var pipeline = new SegmentPipeline(provider,arbiter,offlineMiss(),sink,recorder);
            var stopWaiting = new CompletableFuture<Void>();
            var waiting = CompletableFuture.supplyAsync(() -> pipeline.handleSegment(PCM,CTX,"u","seg",
                    (OperationSink) () -> operations,OnlineAsrSink.NOOP,null,stopWaiting));
            var gate = entered.get(2,TimeUnit.SECONDS);
            assertSame(operations,gate);
            if (stop) {
                stopWaiting.complete(null);
                assertNull(waiting.get(2,TimeUnit.SECONDS));
            } else {
                assertNotNull(waiting.get(2,TimeUnit.SECONDS));
                assertEquals("safety_timeout",log.getFirst().reason());
            }
            assertTrue(gate.tryStart());
            assertTrue(model.complete(Reply.ofText("late")));
            assertEquals("late",consumer.get(2,TimeUnit.SECONDS));
        }
    }

    @Test
    void stopWaitingReturnsNullWithoutCancellingProvider() throws Exception {
        // 会话层撤销输出：handleSegment 立即返回 null，provider、future 和仲裁继续自然完成。
        AtomicBoolean providerCancelled = new AtomicBoolean();
        AtomicBoolean futureCancelled = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<OnlineSpeechResult> pending = new CompletableFuture<>() {
            @Override public boolean cancel(boolean interrupt) {
                futureCancelled.set(true);
                return super.cancel(interrupt);
            }
        };
        OnlineSpeechProvider hung = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                entered.countDown();
                return pending;
            }
            @Override public void cancel(String uid) { providerCancelled.set(true); }
            @Override public String id() { return "hung"; }
        };
        RaceArbiter arb = arbiter();
        CompletableFuture<Optional<String>> offlineRaw = new CompletableFuture<>();
        TurnRecognizer pendingOffline = (turnId, input, context) -> offlineRaw.thenApply(raw -> Optional.empty());
        SegmentPipeline p = new SegmentPipeline(hung, arb, pendingOffline, sink, recorder);
        CompletableFuture<Void> stopWaiting = new CompletableFuture<>();

        CompletableFuture<SegmentPipeline.SegmentResult> result = CompletableFuture.supplyAsync(
                () -> p.handleSegment(PCM, CTX, "u-stop", "seg-stop",
                        OnlineAudioSink.NOOP, OnlineAsrSink.NOOP, null, stopWaiting));
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        stopWaiting.complete(null);

        assertNull(result.get(1, TimeUnit.SECONDS), "输出权限撤销后不返回可下发结果");
        assertFalse(providerCancelled.get(), "停止等待不得取消 provider");
        assertFalse(futureCancelled.get(), "停止等待不得取消候选 future");
        assertTrue(log.isEmpty());
        assertTrue(events.isEmpty());
    }

    @Test
    void stopWaitingNeverReleasesBufferedAudioPastGate() throws Exception {
        // 输出权限撤销后，即使在线候选自行完成，缓冲音频也永不过仲裁门。
        CompletableFuture<Optional<String>> offlineRaw = new CompletableFuture<>();
        TurnRecognizer delayedOffline = (turnId, input, context) -> offlineRaw.thenApply(raw -> Optional.empty());
        List<String> audioEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch entered = new CountDownLatch(1);
        OnlineSpeechProvider streaming = new OnlineSpeechProvider() {
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid) {
                throw new AssertionError("stream overload expected");
            }
            @Override public CompletableFuture<OnlineSpeechResult> process(
                    byte[] pcm, SessionContext ctx, String uid, OnlineAudioSink sink) {
                entered.countDown();
                sink.onStart(24_000, 1, "pcm_s16le"); // 离线仍 pending：gate 只缓冲不放行
                sink.onChunk(new byte[]{1, 2});
                return CompletableFuture.completedFuture(new OnlineSpeechResult(
                        Reply.ofAudio("audio/wav", new byte[]{1}, "ok", null), "你好"));
            }
            @Override public String id() { return "stream-gate"; }
        };
        SegmentPipeline p = new SegmentPipeline(
                streaming, arbiter(), delayedOffline, sink, recorder);
        OnlineAudioSink downstream = new OnlineAudioSink() {
            @Override public void onStart(int rate, int channels, String encoding) { audioEvents.add("start"); }
            @Override public void onChunk(byte[] pcm) { audioEvents.add("chunk"); }
            @Override public void onComplete(String text, Intent intent) { audioEvents.add("end"); }
        };

        CompletableFuture<Void> stopWaiting = new CompletableFuture<>();
        CompletableFuture<SegmentPipeline.SegmentResult> result = CompletableFuture.supplyAsync(() ->
                p.handleSegment(PCM, CTX, "u-gate-stop", "seg-gate-stop", downstream,
                        OnlineAsrSink.NOOP, null, stopWaiting));
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        stopWaiting.complete(null);

        assertNull(result.get(1, TimeUnit.SECONDS));
        offlineRaw.complete(Optional.empty()); // 在线候选照常完成——输出已被 gate 拒绝
        Thread.sleep(50);
        assertTrue(audioEvents.isEmpty(), "输出撤销后缓冲音频不得越过仲裁门");
        // 仲裁流水线不感知会话/gate 生命周期：离线 miss 后 LLM 照常胜出并记录，
        // 但下游输出 gate 独立保证音频、UI 和业务结果不再采用。
        assertEquals(List.of("llm_reply"), log.stream().map(DecisionEntry::reason).toList());
        assertTrue(events.stream().anyMatch(e -> TelemetryStages.CLOUD_ARBITER_WON.equals(e.stage())),
                "候选胜出事件应独立于下游输出撤销: " + events);
    }

    // ------------------------------------------------------------ ASR 失败路径

    @Test
    void asrFailureCannotStartNlu() {
        var p = pipeline(asrFails(), (turnId, input, context) -> { throw new AssertionError("no ASR final"); });
        assertNull(p.handleSegment(PCM, CTX, "u-1").intent());
        assertEquals("asr_failed_fallback", log.get(0).reason());
    }

    @Test
    void asrFailureOfflineMissFallsBack() {
        // ASR 抛异常 + 离线未命中 → asr_failed_fallback 兜底话术
        SegmentPipeline p = pipeline(asrFails(), offlineMiss());
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("asr_failed_fallback", log.get(0).reason());
        assertEquals("网络开小差了，请稍后再试", r.speakText());
        assertNull(r.intent());
        assertNull(r.asrText());
        assertEquals(1, log.size());
    }

    @Test
    void asrFailureOfflineSlowTimesOutFallsBack() {
        // ASR 失败 + 离线在 ASR_FAIL_WAIT 之后才到 → 窗口超时，仍走 asr_failed_fallback
        TurnRecognizer slowOffline = (turnId, input, context) -> new CompletableFuture<>();
        SegmentPipeline p = pipeline(asrFails(), slowOffline);
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("asr_failed_fallback", log.get(0).reason());
        assertEquals("网络开小差了，请稍后再试", r.speakText());
        assertEquals(1, log.size(), "迟到的离线命中不得写日志");
    }

    @Test
    void blankTranscriptionFallsBack() {
        // ASR 返回空白 → 等同 ASR 失败（离线未命中）→ asr_failed_fallback
        SegmentPipeline p = pipeline(asr("   "), offlineMiss());
        SegmentPipeline.SegmentResult r = p.handleSegment(PCM, CTX, "u-1");
        assertEquals("asr_failed_fallback", log.get(0).reason());
        assertEquals("网络开小差了，请稍后再试", r.speakText());
    }

    /** 语义 kind：intent 非空 → action，否则 text（pipeline 层无 audio 概念）。 */
    private static String replyKind(SegmentPipeline.SegmentResult r) {
        return r.intent() != null ? "action" : "text";
    }

    // ------------------------------------------------------------ 链路插桩（Task 4）

    @Test
    void recordsCloudAsrAndArbiterEvents() {
        // 纯云端轮次（离线未命中）：cloud_asr ok 事件（text + durationMs）+
        // B3 仲裁过程事件 received(llm) + won(llm, priority, decision=llm_reply)
        SegmentPipeline p = pipeline(asr("空调调到二十四度"), offlineMiss());
        p.handleSegment(PCM, CTX, "utt-9");

        TelemetryEvent asrEvent = events.stream()
                .filter(e -> TelemetryStages.CLOUD_ASR.equals(e.stage()))
                .findFirst().orElseThrow();
        assertEquals("info", asrEvent.level());
        assertEquals("空调调到二十四度", asrEvent.payload().get("text"));
        assertTrue(asrEvent.payload().containsKey("durationMs"), "cloud_asr 事件应带 durationMs");

        TelemetryEvent receivedEvent = events.stream()
                .filter(e -> TelemetryStages.CLOUD_ARBITER_RECEIVED.equals(e.stage()))
                .findFirst().orElseThrow();
        assertEquals("info", receivedEvent.level());
        assertEquals("llm", receivedEvent.payload().get("route"));

        TelemetryEvent wonEvent = events.stream()
                .filter(e -> TelemetryStages.CLOUD_ARBITER_WON.equals(e.stage()))
                .findFirst().orElseThrow();
        assertEquals("info", wonEvent.level());
        assertEquals("llm", wonEvent.payload().get("route"));
        assertEquals("priority", wonEvent.payload().get("reason"));
        assertEquals("llm_reply", wonEvent.payload().get("decision"));
    }

    @Test
    void recordsAsrFailureWithoutInventingNluWinner() {
        pipeline(asrFails(), offlineMiss()).handleSegment(PCM, CTX, "utt-10");
        TelemetryEvent asrEvent = events.stream()
                .filter(e -> TelemetryStages.CLOUD_ASR.equals(e.stage()))
                .findFirst().orElseThrow();
        assertEquals("warn", asrEvent.level());
        assertTrue(asrEvent.payload().containsKey("error"), "ASR 失败事件应带 error");

        assertTrue(events.stream().noneMatch(e -> "nlu-traditional".equals(e.payload().get("route"))));
    }

    @Test void bothBusinessBackendsRejectContradictionsInVoiceAndText() throws Exception {
        for (String receipt : List.of("车窗现已关闭", "所有车窗均已关闭", "车窗现在已经关上了", "车窗已打开。随后又关上了")) {
            LlmProvider model = (t, ctx) -> {
                ActionPolicy.forRequest(t, ctx, com.autovoice.server.businesscatalog.VehicleAgentTools.definitions());
                return CompletableFuture.completedFuture(Reply.ofAction(windowIntent(), receipt));
            };
            var classic = new ClassicOnlineSpeechProvider(asr("打开车窗"), model);
            try (var hybrid = new HybridBusinessChatSpeechProvider(asr("打开车窗"),
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), null)) {
                for (var result : List.of(classic.process(PCM, CTX, "classic").get(2, TimeUnit.SECONDS),
                        hybrid.process(PCM, CTX, "hybrid").get(2, TimeUnit.SECONDS),
                        classic.processText("打开车窗", CTX, "ct").get(2, TimeUnit.SECONDS),
                        hybrid.processText("打开车窗", CTX, "ht").get(2, TimeUnit.SECONDS))) {
                    assertNull(result.reply().intent());
                    assertEquals(ActionPolicy.CLARIFICATION, result.reply().speakText());
                }
            }
        }
    }
}
