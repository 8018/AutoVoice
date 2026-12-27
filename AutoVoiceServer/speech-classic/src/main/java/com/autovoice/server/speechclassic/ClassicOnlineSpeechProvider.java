package com.autovoice.server.speechclassic;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.contracts.asr.AsrException;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.businesscatalog.DialogueControlNlu;
import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.businesscatalog.TravelGuideProvider;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/** 现有在线链路适配器：PCM → ASR → DeepSeek；不改变原有请求和工具循环。 */
public final class ClassicOnlineSpeechProvider implements OnlineSpeechProvider, OnlineTextProvider {

    private final ChatEntryPolicy chatEntry;
    private final AsrProvider asr;
    private final LlmProvider llm;
    private final com.autovoice.server.contracts.dialogue.BusinessDialogue businessDialogue;
    private final TravelGuideProvider travelGuide;
    private final com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher;

    public ClassicOnlineSpeechProvider(AsrProvider asr, LlmProvider llm) {
        this(asr, llm, TravelGuideProvider.NONE);
    }

    public ClassicOnlineSpeechProvider(AsrProvider asr, LlmProvider llm, TravelGuideProvider travelGuide) {
        this(asr, llm, travelGuide, com.autovoice.server.businesscatalog.context.LocationContextEnricher.NONE);
    }

    public ClassicOnlineSpeechProvider(AsrProvider asr, LlmProvider llm, TravelGuideProvider travelGuide,
            com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher) {
        this(asr, llm, travelGuide, locationEnricher, com.autovoice.server.contracts.dialogue.BusinessDialogue.NONE);
    }

    public ClassicOnlineSpeechProvider(AsrProvider asr, LlmProvider llm, TravelGuideProvider travelGuide,
            com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher,
            com.autovoice.server.contracts.dialogue.BusinessDialogue businessDialogue) {
        this(asr, llm, travelGuide, locationEnricher, businessDialogue, ChatEntryPolicy.DELEGATED);
    }

    public ClassicOnlineSpeechProvider(AsrProvider asr, LlmProvider llm, TravelGuideProvider travelGuide,
            com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher,
            com.autovoice.server.contracts.dialogue.BusinessDialogue businessDialogue, ChatEntryPolicy chatEntry) {
        this.chatEntry = Objects.requireNonNull(chatEntry);
        this.businessDialogue = Objects.requireNonNull(businessDialogue, "businessDialogue");
        this.asr = Objects.requireNonNull(asr, "asr");
        this.llm = Objects.requireNonNull(llm, "llm");
        this.travelGuide = Objects.requireNonNull(travelGuide, "travelGuide");
        this.locationEnricher = Objects.requireNonNull(locationEnricher, "locationEnricher");
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(
            byte[] pcm16k, SessionContext context, String utteranceId) {
        return process(pcm16k, context, utteranceId, OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(
            byte[] pcm16k, SessionContext context, String utteranceId,
            OnlineAudioSink replySink, OnlineAsrSink asrSink) {
        final AttemptTicket ticket;
        try { ticket = OperationSink.stages(replySink).reserve(ProviderPricing.ASR); }
        catch (StageGate.Revoked denied) { return CompletableFuture.failedFuture(denied); }
        final String text;
        try {
            text = asr.transcribe(pcm16k, context);
            if (text == null || text.isBlank()) {
                throw new CompletionException(new AsrException("ASR returned blank text"));
            }
            ticket.settle(ProviderPricing.fixed(ProviderPricing.ASR));
            // ASR 一完成立即独立输出，不等待 LLM/NLU，更不等待语义仲裁。
            asrSink.onTurnEstablished();
            asrSink.onResult(text, true);
        } catch (Exception e) {
            asrSink.onError(e);
            if (e instanceof CompletionException completion) throw completion;
            throw new CompletionException(e);
        }
        return completeFromText(text, context, utteranceId, text, replySink);
    }

    @Override
    public OnlineSpeechStream openStream(SessionContext context, String utteranceId,
                                         OnlineAudioSink audioSink, OnlineAsrSink asrSink) {
        if (!(asr instanceof StreamingAsrProvider streaming)) {
            return null;
        }
        var ticket = OperationSink.stages(audioSink).reserve(ProviderPricing.ASR);
        StreamingAsrSession session = streaming.start(context, asrSink);
        return new OperationSink.Stream() {
            @Override public void append(byte[] pcm16k) { session.append(pcm16k); }
            @Override public CompletableFuture<OnlineSpeechResult> finish(OperationSink documents) {
                OnlineAudioSink output = documents == null ? audioSink : documents;
                return session.finishWithin(streaming.finishTimeoutMs(), TimeUnit.MILLISECONDS)
                        .thenCompose(text -> {
                    if (text == null || text.isBlank()) {
                        return CompletableFuture.failedFuture(new AsrException("ASR returned blank text"));
                    }
                    ticket.settle(ProviderPricing.fixed(ProviderPricing.ASR));
                    return completeFromText(text, context, utteranceId, text, output);
                });
            }
            @Override public void cancel() { session.cancel(); }
        };
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> processText(
            String text, SessionContext context, String utteranceId) {
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("text input is blank"));
        }
        return processText(text, context, utteranceId, OnlineAudioSink.NOOP);
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> processText(
            String text, SessionContext context, String utteranceId, OnlineAudioSink sink) {
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("text input is blank"));
        }
        return completeFromText(text, context, utteranceId, "", sink);
    }

    /**
     * 执行业务域文本理解（位置补全 → 对话控制 → 业务对话/导航 → LLM → 旅游攻略预备）。
     * 供经典链路与混合闲聊链路共同复用，避免业务编排逻辑重复。
     */
    public CompletableFuture<OnlineSpeechResult> completeBusinessText(
            String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink) {
        return completeFromText(text, context, utteranceId, asrText, sink);
    }

    private CompletableFuture<OnlineSpeechResult> completeFromText(
            String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink) {
        var gate = OperationSink.stages(sink);
        if (!gate.tryStart()) return OperationSink.revoked();
        var safe = ActionPolicy.ensureTurn(text, ContentSafety.cleanMemory(context));
        if (ContentSafety.blockedInput(text, safe)) {
            return CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText(ContentSafety.REFUSAL), ""));
        }
        if (!gate.tryStart()) return OperationSink.revoked();
        return locationEnricher.then(safe, gate,
                enriched -> completeEnriched(text, enriched, utteranceId, asrText, sink, gate));
    }

    private CompletableFuture<OnlineSpeechResult> completeEnriched(
            String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink,
            StageGate gate) {
        if (!gate.tryStart()) return OperationSink.revoked();
        var control = DialogueControlNlu.reply(text, utteranceId);
        if (control.isEmpty()) {
            var entry = chatEntry.reply(text, context, utteranceId, asrText != null && !asrText.isBlank());
            if (entry.isPresent()) {
                if (!gate.tryStart()) return OperationSink.revoked();
                return CompletableFuture.completedFuture(new OnlineSpeechResult(ActionPolicy.current(text, context).guard(entry.get()), asrText));
            }
        }
        var connection = NavigationTurns.connection(context);
        // Navigation and business dialogue can defer their model fallback.
        LlmProvider model = new LlmProvider() {
            @Override public CompletableFuture<Reply> chat(String input, SessionContext fixed) {
                return llm.chat(input, ActionPolicy.modelContext(text, input, fixed), null, gate);
            }
            @Override public CompletableFuture<Reply> chat(String input, SessionContext fixed, String id) {
                return llm.chat(input, ActionPolicy.modelContext(text, input, fixed), id, gate);
            }
        };
        CompletableFuture<com.autovoice.server.contracts.dialogue.Reply> source = control
                .map(CompletableFuture::completedFuture)
                .orElseGet(() -> connection != null
                        ? connection.service().complete(context, text, utteranceId, model, gate)
                        : businessDialogue.complete(context, text, (fixed, input) -> {
                            if (!gate.tryStart()) return OperationSink.revoked();
                            return fixed != null && fixed.attrs().get(NavigationTurns.READ_ONLY) instanceof NavigationTurns readOnly
                                ? readOnly.complete(fixed,input,utteranceId,model,gate)
                                : model.chat(input, fixed, utteranceId);
                        }));
        CompletableFuture<OnlineSpeechResult> out = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                source.cancel(mayInterruptIfRunning);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        source.whenComplete((reply, error) -> {
            if (com.autovoice.server.contracts.ContentSafetyPolicy.Blocked.causedBy(error)
                    || (reply != null && "audio".equals(reply.kind()))) {
                out.complete(new OnlineSpeechResult(Reply.ofText(ContentSafety.REFUSAL), ""));
            } else if (error != null) out.completeExceptionally(error);
            else if (!gate.tryStart()) out.completeExceptionally(new java.util.concurrent.CancellationException());
            else {
                // Use the original utterance even if a dialogue fallback rewrote the model input.
                var prepared = reply.navigation() != null ? reply : travelGuide.prepare(reply, text, context, utteranceId, sink);
                out.complete(new OnlineSpeechResult(ActionPolicy.current(text, context).guard(prepared), asrText));
            }
        });
        return out;
    }

    @Override
    public boolean defersBusinessSpeech() { return true; }

    @Override
    public String id() {
        return "classic";
    }

    @Override public void cancel(String utteranceId) {
        travelGuide.cancel(null, utteranceId);
    }

    @Override public void cancel(SessionContext context, String utteranceId) {
        travelGuide.cancel(context, utteranceId);
    }

    @Override public void admitTravel(SessionContext context, String utteranceId) {
        travelGuide.admit(context, utteranceId);
    }
}
