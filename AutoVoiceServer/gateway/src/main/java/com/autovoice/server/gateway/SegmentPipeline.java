package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.businesscatalog.PendingSpeech;
import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.arbitration.DecisionSink;
import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.arbitration.ArbiterDecision;
import com.autovoice.server.arbitration.CloudArbiterEvent;
import com.autovoice.server.arbitration.DecisionEntry;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.SpeakTexts;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryStages;

import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One online ASR final feeds both the business provider and the NLU candidate. */
public final class SegmentPipeline {

    /** 兜底话术（spec §7.2，与 RaceArbiter 的 safety 兜底文本一致）。 */
    public static final String FALLBACK_TEXT = "网络开小差了，请稍后再试";

    /** 兜底决策日志 reason（protocol.md §6.1 修订表）。 */
    public static final String REASON_ASR_FAILED = "asr_failed_fallback";
    public static final String REASON_ARBITRATION_FAILED = "arbitration_failed_fallback";

    private static final String ARBITER_CLOUD = "cloud";
    /** LLM 胜出/安全兜底的路由（与 RaceArbiter sink 日志取值一致，Task 4 插桩复用）。 */
    private static final String ROUTE_LLM = "llm";

    private final OnlineSpeechProvider online;
    private final RaceArbiter arbiter;
    private final TurnRecognizer nlu;
    private final DecisionSink sink;
    /** 链路事件记录器（Task 4 插桩：cloud_asr / cloud_arbiter_received|won|lost；禁用时 Noop）。 */
    private final TelemetryRecorder recorder;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SegmentPipeline.class);

    /**
     * @param recorder     链路事件记录器（Task 4 起；telemetry 未启用时由装配层注入 Noop）
     */
    public SegmentPipeline(OnlineSpeechProvider online, RaceArbiter arbiter,
                           TurnRecognizer nlu, DecisionSink sink,
                           TelemetryRecorder recorder) {
        this.online = online;
        this.arbiter = arbiter;
        this.nlu = nlu;
        this.sink = sink;
        this.recorder = recorder;
    }

    /**
     * 一段录音的处理结果：Classic 通常为 text/action，S2S 可带 mime/audio；
     * text 供 kind=text 下行（与 speakText 同带，端侧 parseReply 对 kind=text 强读 text 字段），
     * intent 非空时下行 kind=action；asrText = NLU胜出时的NLU原文，否则 ASR 识别文本。
     */
    public record SegmentResult(String text, String speakText, Intent intent, String asrText,
                                String mime, byte[] audio, boolean streamed, String actionId,
                                long actionExpiresAtMs, com.autovoice.server.contracts.dialogue.DialogueProposal dialogue,
                                com.autovoice.server.contracts.dialogue.Reply.NavigationProposal navigation, boolean traditionalNlu) {
        public SegmentResult(String text, String speakText, Intent intent, String asrText, String mime, byte[] audio,
                             boolean streamed, String actionId, long actionExpiresAtMs,
                             com.autovoice.server.contracts.dialogue.DialogueProposal dialogue,
                             com.autovoice.server.contracts.dialogue.Reply.NavigationProposal navigation) {
            this(text,speakText,intent,asrText,mime,audio,streamed,actionId,actionExpiresAtMs,dialogue,navigation,false);
        }
        // Only a winning, validated NLU candidate may take this path. Never trust intent.source.
        static SegmentResult command(ArbiterDecision decision, String echo) {
            var reply = decision.reply();
            if (!"nlu_won".equals(decision.reason()) || !"action".equals(reply.kind())
                    || reply.intent()==null || reply.dialogue()!=null || reply.data()!=null)
                throw new IllegalArgumentException("Invalid traditional command");
            Intent intent = reply.intent();
            // A validated command can still carry the suppressed transcript in rawSemantic.
            if ((echo == null || echo.isBlank()) && intent.rawSemantic() != null) {
                intent = Intent.of(intent.schemaVersion(), intent.domain(), intent.intent(), intent.slots(),
                        intent.confidence(), intent.source(), null);
            }
            return new SegmentResult(null,reply.speakText(),intent,echo,null,null,false,null,0L,null,null,true);
        }

        public SegmentResult(String text, String speakText, Intent intent, String asrText, String mime, byte[] audio,
                             boolean streamed, String actionId, long actionExpiresAtMs,
                             com.autovoice.server.contracts.dialogue.DialogueProposal dialogue) {
            this(text,speakText,intent,asrText,mime,audio,streamed,actionId,actionExpiresAtMs,dialogue,null);
        }
        public SegmentResult(String text, String speakText, Intent intent, String asrText, String mime, byte[] audio, boolean streamed, String actionId, long actionExpiresAtMs) {
            this(text,speakText,intent,asrText,mime,audio,streamed,actionId,actionExpiresAtMs,null);
        }
        public SegmentResult(String text, String speakText, Intent intent, String asrText) {
            this(text, speakText, intent, asrText, null, null, false, null, 0L);
        }

        SegmentResult asStreamed() {
            return new SegmentResult(text, speakText, intent, asrText, mime, audio, true, actionId,
                    actionExpiresAtMs, dialogue, navigation, traditionalNlu);
        }

        /** D07a:输出准入后签发动作身份,随下行携带;缓存重放复用同一 actionId。 */
        SegmentResult withActionId(String actionId, long actionExpiresAtMs) {
            return new SegmentResult(text, speakText, intent, asrText, mime, audio, streamed,
                    actionId, actionExpiresAtMs, dialogue, navigation, traditionalNlu);
        }

        /** D14c:签发失败(如审计写失败)时降级——不携带 actionId,客户端不会执行该动作。 */
        SegmentResult withoutAction() {
            return new SegmentResult(text, speakText, intent, asrText, mime, audio, streamed,
                    null, 0L, dialogue);
        }
    }

    static SegmentResult refusal() {
        return new SegmentResult(ContentSafety.REFUSAL, ContentSafety.REFUSAL, null, "");
    }

    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId) {
        return handleSegment(pcm, ctx, utteranceId, null);
    }

    /**
     * 处理一段录音（带 segmentId 快照版本）。segmentId 透传到仲裁器：
     * pending 占位事件携带它（B5），端侧据此对账当前话语——异步回调不可读调用方的
     * 可变字段（可能已被下一轮覆盖），必须走参数快照。
     */
    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId, String segmentId) {
        return handleSegment(pcm, ctx, utteranceId, segmentId, OnlineAudioSink.NOOP);
    }

    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId,
                                       String segmentId, OnlineAudioSink downstreamAudio) {
        return handleSegment(pcm, ctx, utteranceId, segmentId, downstreamAudio, OnlineAsrSink.NOOP);
    }

    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId,
                                       String segmentId, OnlineAudioSink downstreamAudio,
                                       OnlineAsrSink downstreamAsr) {
        return handleSegment(pcm, ctx, utteranceId, segmentId, downstreamAudio, downstreamAsr, null);
    }

    /** audio_start 时已启动的在线流候选；非空时不再重复调用完整 PCM process。 */
    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId,
                                       String segmentId, OnlineAudioSink downstreamAudio,
                                       OnlineAsrSink downstreamAsr,
                                       CompletableFuture<OnlineSpeechResult> streamingOnline) {
        return handleSegment(pcm, ctx, utteranceId, segmentId, downstreamAudio, downstreamAsr,
                streamingOnline, null);
    }

    /**
     * 带会话层停止等待信号的版本。信号胜出时只关闭本轮输出门并让调用线程返回；候选和
     * {@link RaceArbiter} 继续自然完成，因此新轮次推进与候选生命周期互不耦合。
     */
    public SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId,
                                       String segmentId, OnlineAudioSink downstreamAudio,
                                       OnlineAsrSink downstreamAsr,
                                       CompletableFuture<OnlineSpeechResult> streamingOnline,
                                       CompletableFuture<?> stopWaiting) {
        return handleSegment(pcm, ctx, utteranceId, segmentId, downstreamAudio, downstreamAsr,
                streamingOnline, stopWaiting, new CompletableFuture<>());
    }

    SegmentResult handleSegment(byte[] pcm, SessionContext ctx, String utteranceId,
                                String segmentId, OnlineAudioSink downstreamAudio,
                                OnlineAsrSink downstreamAsr, CompletableFuture<OnlineSpeechResult> streamingOnline,
                                CompletableFuture<?> stopWaiting, CompletableFuture<String> transcript) {
        // The transcript may outlive the socket. Avoid retaining this pipeline and its provider.
        var recognizer = nlu;
        SessionContext turn = streamingOnline == null ? ActionPolicy.beginTurn(ctx) : ctx;
        var trustedInput = new java.util.concurrent.atomic.AtomicReference<>("");
        var nluF = transcript.thenCompose(text -> text.isBlank()
                ? TurnRecognizer.NONE.validated(utteranceId, text, null) : recognizer.validated(utteranceId, text,
                com.autovoice.server.contracts.TurnContext.from(ctx)));
        OnlineAsrSink fork = new OnlineAsrSink() {
            public void onTurnEstablished() { downstreamAsr.onTurnEstablished(); }
            public void onError(Throwable error) { downstreamAsr.onError(error); }
            public void onResult(String text, boolean last) {
                downstreamAsr.onResult(text, last);
                // Standalone pipelines also need the final, after downstream publication.
                if (last && text != null && !text.isBlank()) transcript.complete(text);
            }
        };
        CloudAudioGate audioGate = new CloudAudioGate(nluF, downstreamAudio);
        long onlineStart = System.currentTimeMillis();
        final CompletableFuture<OnlineSpeechResult> onlineF;
        try {
            // ASR 事件旁路 audioGate/RaceArbiter；只让 NLU reply 与回答音频/文本受仲裁。
            onlineF = streamingOnline != null
                    ? streamingOnline
                    : online.process(pcm, turn, utteranceId, audioGate, fork);
        } catch (RuntimeException e) {
            audioGate.abort(e);
            recordOnlineStartFailure(utteranceId, onlineStart);
            return fallback(ctx, utteranceId, REASON_ASR_FAILED);
        }
        CompletableFuture<OnlineSpeechResult> checked = onlineF.handle((value, error) -> {
            if (error != null || value == null || value.reply() == null) {
                Throwable failure = error != null ? error : new IllegalStateException("online returned no reply");
                // Close buffered audio before publishing terminal failure to arbitration. A later
                // nlu miss must not flush failed audio and suppress the fallback reply.
                audioGate.abort(failure);
                transcript.complete("");
                throw new java.util.concurrent.CompletionException(failure);
            }
            // Only a separately published final can authorize an action. The provider's
            // result may supply a fallback transcript for NLU, never its own permission.
            String input = transcript.state() == Future.State.SUCCESS ? transcript.resultNow() : "";
            trustedInput.set(input);
            var actions = ActionPolicy.current(input, turn);
            if (!actions.permitsReply(value.reply()) || !audioGate.seal(actions, value.reply().intent())) {
                audioGate.clarify();
                transcript.complete("");
                return new OnlineSpeechResult(Reply.ofText(ActionPolicy.CLARIFICATION), input);
            }
            transcript.complete(value.asrText());
            return new OnlineSpeechResult(actions.guard(value.reply()), value.asrText());
        });
        try {
            CompletableFuture<ArbiterDecision> decisionFuture = arbiter.decide(
                    nluF.thenApply(o -> o.orElse(null)), checked.thenApply(OnlineSpeechResult::reply),
                    ctx, utteranceId, segmentId);
            if (stopWaiting != null) {
                CompletableFuture.anyOf(decisionFuture, stopWaiting).join();
                if (stopWaiting.isDone()) {
                    // 会话层已撤销本轮输出资格。仲裁和候选继续自然完成；这里只释放等待者。
                    // CloudAudioGate.reject 同时保证此前缓冲的 S2S 音频不会越过旧轮边界。
                    audioGate.reject();
                    return null;
                }
            }
            ArbiterDecision decision = decisionFuture.join();
            String reason = decision.reason();
            if (stopWaiting != null && stopWaiting.isDone()) {
                audioGate.reject();
                return null;
            }
            if ("nlu_won".equals(reason)) {
                audioGate.reject();
                String echo = decision.nluText();
                return SegmentResult.command(decision, ContentSafety.blockedInput(echo, ctx) ? "" : echo);
            }
            if ("safety_timeout".equals(reason) || "online_failed".equals(reason)) {
                audioGate.abort("online_failed".equals(reason)
                        ? new IllegalStateException("online speech candidate failed")
                        : new java.util.concurrent.TimeoutException("online speech timed out"));
                SegmentResult result = toResult(decision, "", ctx, utteranceId);
                return audioGate.streamed() ? result.asStreamed() : result;
            }
            // RaceArbiter may release online after its finite nlu grace period even if
            // the nlu future is still pending. Mirror that decision in the chunk gate
            // so buffered audio cannot leak later, after a full fallback reply/connection close.
            if (!OperationSink.active(downstreamAudio)) {
                audioGate.reject();
                return null;
            }
            if (!ActionPolicy.current(trustedInput.get(), turn).permitsReply(decision.reply()))
                audioGate.clarify();
            audioGate.release();
            if (audioGate.denied()) {
                var clarification = new SegmentResult(ActionPolicy.CLARIFICATION, ActionPolicy.CLARIFICATION,
                        null, trustedInput.get());
                return audioGate.streamed() ? clarification.asStreamed() : clarification;
            }
            OnlineSpeechResult onlineResult = checked.state() == Future.State.SUCCESS ? checked.resultNow() : null;
            recordOnlineSuccess(onlineResult, utteranceId, onlineStart, NavigationTurns.protects(ctx));
            // 仲裁过程事件（received/won/lost）由 RaceArbiter 经 eventSink 发出（B3），
            // 此处不再事后补记，避免与竞速时序冲突
            SegmentResult result = toResult(decision,
                    onlineResult == null ? "" : onlineResult.asrText(), ctx, utteranceId);
            return audioGate.streamed() && "audio".equals(decision.reply().kind())
                    ? result.asStreamed() : result;
        } catch (Exception e) {
            onlineF.cancel(true);
            audioGate.abort(e);
            LOG.error("arbitration_failed_fallback");
            SegmentResult result = fallback(ctx, utteranceId, REASON_ARBITRATION_FAILED);
            return audioGate.streamed() ? result.asStreamed() : result;
        }
    }

    /**
     * B3 事件映射：{@link CloudArbiterEvent} → telemetry 插桩（cloud_arbiter_received /
     * cloud_arbiter_won / cloud_arbiter_lost）。静态方法：RaceArbiter 的 eventSink 由
     * 装配方（VoiceGatewayHandler）以 {@code (uid, e) -> recordArbiterEvent(recorder, uid, e)}
     * 注入；ASR 失败降级路径（不经过 RaceArbiter）在本类直调。
     *
     * @param recorder 链路事件记录器（telemetry 禁用时 Noop）
     * @param utteranceId 事件所属轮次（迟到事件可能在任何后续段之后触发，必须绑定正确轮次）
     * @param event      仲裁过程事件
     */
    static void recordArbiterEvent(TelemetryRecorder recorder, String utteranceId,
                                   CloudArbiterEvent event) {
        switch (event.kind()) {
            case RECEIVED -> recorder.record(utteranceId, TelemetryStages.CLOUD_ARBITER_RECEIVED, "info",
                    Map.of("route", event.route()));
            case WON -> recorder.record(utteranceId, TelemetryStages.CLOUD_ARBITER_WON, "info",
                    Map.of("route", event.route(), "reason", event.reason().wire(),
                            "decision", event.decisionReason()));
            case LOST -> recorder.record(utteranceId, TelemetryStages.CLOUD_ARBITER_LOST, "warn",
                    Map.of("route", event.route(), "reason", event.reason().wire()));
            case PENDING -> recorder.record(utteranceId, TelemetryStages.CLOUD_ARBITER_PENDING, "info",
                    Map.of("route", event.route(), "reason", event.reason().wire()));
        }
    }

    private void recordOnlineStartFailure(String utteranceId, long start) {
        LOG.error("online speech failed before candidate start");
        recorder.record(utteranceId, TelemetryStages.CLOUD_ASR, "warn",
                Map.of("backend", online.id(), "error", "provider_error",
                        "durationMs", elapsedMs(start)));
    }

    private void recordOnlineSuccess(OnlineSpeechResult result, String utteranceId, long start, boolean redact) {
        if (result == null || result.asrText().isBlank() || ContentSafety.blocked("asr", result.asrText())) return;
        var event = new com.autovoice.server.contracts.telemetry.TelemetryEvent(
                TelemetryStages.CLOUD_ASR, System.currentTimeMillis(), "info",
                Map.of("backend", online.id(), "text", redact ? "[redacted]" : result.asrText(), "durationMs", elapsedMs(start)));
        recorder.recordRecognition(utteranceId, event, result.asrText());
    }

    /** 耗时（毫秒，最小 1 防止 0 被面板当缺省值）。 */
    private static long elapsedMs(long start) {
        return Math.max(1, System.currentTimeMillis() - start);
    }

    /** 仲裁结果 → SegmentResult；按 kind 分支，无音频语义（text/action 双形态）。 */
    private SegmentResult toResult(ArbiterDecision decision, String asrText,
                                   SessionContext ctx, String utteranceId) {
        Reply reply = decision.reply();
        // 两路都保留同一份 ASR 原文。
        String textForAsr = decision.nluText() != null ? decision.nluText() : asrText;
        switch (reply.kind()) {
            case "navigation" -> {
                return new SegmentResult(null,null,null,null,null,null,false,null,0L,null,reply.navigation());
            }
            case "dialogue" -> {
                return new SegmentResult(null, null, null, textForAsr, null, null, false, null, 0L, reply.dialogue());
            }
            case "action" -> {
                Intent intent = reply.intent();
                String speakText = reply.speakText();
                if (speakText == null || speakText.isBlank()) {
                    return fallback(ctx, utteranceId, REASON_ARBITRATION_FAILED);
                }
                return new SegmentResult(null, speakText, intent, textForAsr);
            }
            case "text" -> {
                String text = reply.text();
                if (text == null || text.isBlank()) {
                    return fallback(ctx, utteranceId, REASON_ARBITRATION_FAILED);
                }
                // text + speakText 同带（端侧 parseReply 对 kind=text 强读 text 字段）
                return new SegmentResult(text, text, null, textForAsr);
            }
            case "audio" -> {
                if (reply.mime() == null || reply.data() == null || reply.data().length == 0) {
                    return fallback(ctx, utteranceId, REASON_ARBITRATION_FAILED);
                }
                return new SegmentResult(null, reply.speakText(), reply.intent(), textForAsr,
                        reply.mime(), reply.data(), false, null, 0L);
            }
            default -> {
                // 防御：未知 kind → 文本化
                String speakText = reply.speakText() != null ? reply.speakText() : reply.text();
                if (speakText == null || speakText.isBlank()) {
                    return fallback(ctx, utteranceId, REASON_ARBITRATION_FAILED);
                }
                return new SegmentResult(speakText, speakText, null, textForAsr);
            }
        }
    }

    static SegmentResult timeoutReply() {
        return new SegmentResult(FALLBACK_TEXT, FALLBACK_TEXT, null, null);
    }

    /**
     * 兜底收敛：记一条决策事件（reason 区分 ASR / 仲裁失败）+ llm 路超时胜出事件
     * （B3 映射：safety 兜底同源，reason=llm_timeout，decision=兜底 reason），返回兜底话术。
     */
    private SegmentResult fallback(SessionContext ctx, String utteranceId, String reason) {
        sink.log(new DecisionEntry(ARBITER_CLOUD, ROUTE_LLM, reason, utteranceId, System.currentTimeMillis()));
        recordArbiterEvent(recorder, utteranceId, CloudArbiterEvent.won(ROUTE_LLM,
                CloudArbiterEvent.Reason.LLM_TIMEOUT, reason));
        return new SegmentResult(null, FALLBACK_TEXT, null, null); // 兜底无识别文本
    }

    /** 服务端云端仲裁门：NLU明确未命中/失败前只缓存在线音频事件。 */
    private static final class CloudAudioGate implements OperationSink {
        private enum State { PENDING, RELEASED, REJECTED }

        private volatile OnlineAudioSink downstream;

        private final Consumer<Runnable> registrar;
        @Override public Consumer<Runnable> cancellationRegistrar() { return registrar; }
        private final List<Consumer<OnlineAudioSink>> buffered = new ArrayList<>();
        private State state = State.PENDING;
        private volatile boolean streamed;
        private final PendingSpeech speech = new PendingSpeech();
        private boolean sealed;
        private boolean denied;
        private Consumer<OnlineAudioSink> completion;
        private boolean closedStream;
        private String terminalSpeech;

        CloudAudioGate(CompletableFuture<Optional<NluHit>> nlu,
                       OnlineAudioSink downstream) {
            registrar = OperationSink.registrar(downstream);
            this.downstream = downstream == null ? OnlineAudioSink.NOOP : downstream;
            nlu.whenComplete((hit, error) -> resolve(error == null && hit != null && hit.isPresent()
                    && isAirConControl(hit.get().intent())));
        }

        private void resolve(boolean nluWon) {
            synchronized (this) {
                if (state != State.PENDING) return;
                state = nluWon ? State.REJECTED : State.RELEASED;
                if (nluWon) {
                    buffered.clear();
                    return;
                }
                // Keep the lock while draining: a concurrently arriving chunk must not
                // overtake the buffered start event after state changes to RELEASED.
                buffered.forEach(event -> event.accept(downstream));
                buffered.clear();
            }
        }

        synchronized boolean seal(ActionPolicy actions, Intent selected) {
            sealed = true;
            // A later action cannot legitimize a separately buffered model stream.
            if (!speech.empty() && !ActionPolicy.NONE.permits(selected)) return false;
            return !denied && speech.permits(terminalSpeech, null, actions);
        }

        synchronized void clarify() {
            sealed = true;
            denied = true;
        }

        synchronized boolean denied() { return denied; }

        synchronized void release() {
            resolve(false);
            if (state != State.RELEASED || !streamed || closedStream) return;
            if (denied) downstream.onComplete(ActionPolicy.CLARIFICATION, null, "");
            else if (completion != null) completion.accept(downstream);
        }

        synchronized void reject() {
            state = State.REJECTED;
            buffered.clear();
            downstream = OnlineAudioSink.NOOP;
        }

        void abort(Throwable error) {
            boolean notify;
            synchronized (this) {
                notify = state == State.RELEASED && streamed;
                state = State.REJECTED;
                buffered.clear();
            }
            var target = downstream;
            downstream = OnlineAudioSink.NOOP;
            if (notify) target.onError(error);
        }

        private void submit(Consumer<OnlineAudioSink> event) {
            boolean release;
            synchronized (this) {
                if (state == State.REJECTED) return;
                if (state == State.PENDING) {
                    buffered.add(event);
                    return;
                }
                release = true;
            }
            if (release) event.accept(downstream);
        }

        @Override
        public synchronized void onStart(int sampleRate, int channels, String encoding) {
            if (sealed) return;
            submit(sink -> {
                streamed = true;
                sink.onStart(sampleRate, channels, encoding);
            });
        }

        @Override
        public synchronized void onChunk(byte[] pcm) {
            if (!sealed && state != State.REJECTED) speech.chunk(pcm);
        }

        @Override
        public synchronized void onReplyText(String text, boolean isFinal) {
            if (!sealed && state != State.REJECTED) speech.text(text, isFinal);
        }

        @Override public void onDocument(String operation, String text) {
            submit(sink -> sink.onDocument(operation, text));
        }

        @Override
        public void onComplete(String speakText, Intent intent) {
            onComplete(speakText, intent, "");
        }

        @Override
        public synchronized void onComplete(String speakText, Intent intent, String asrText) {
            if (sealed || state == State.REJECTED) return;
            sealed = true;
            denied = !speech.permits(speakText, intent);
            if (denied) return; // Never retain rejected or oversized terminal content in a callback.
            // An empty, independently checked end frame can close a stream even if
            // the provider's future remains pending. A later cancellation cannot replace it.
            terminalSpeech = speakText;
            if (speech.empty() && intent == null && ActionPolicy.permitsBeforeInput(speakText)) {
                closedStream = true;
                submit(sink -> sink.onComplete(speakText, null, asrText));
            } else {
                completion = sink -> speech.deliver(sink, speakText, intent, asrText);
            }
        }

        @Override
        public void onError(Throwable error) {
            submit(sink -> sink.onError(error));
        }

        synchronized boolean streamed() {
            return streamed;
        }

        private static boolean isAirConControl(Intent intent) {
            // BEGIN generated operations
            if (intent == null || !"climate".equals(intent.domain())) return false;
            return "apply".equals(intent.intent()) || "power_on".equals(intent.intent()) || "power_off".equals(intent.intent()) || "set_temperature".equals(intent.intent());
            // END generated operations
        }
    }
}
