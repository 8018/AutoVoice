package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.businesscatalog.DialogueControlNlu;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSession;
import com.autovoice.server.businesscatalog.speech.RealtimeChatSink;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 混合在线链路：ASR 先决定会话域；默认业务域走文本 LLM，只有明确口令进入后才把
 * 原始音频交给 Qwen S2S 闲聊。两个模型不共享 prompt、Skill 或工具执行权限。
 */
public final class HybridBusinessChatSpeechProvider
        implements OnlineSpeechProvider, OnlineTextProvider, RealtimeChatProvider, AutoCloseable {

    public static final String ENTER_CHAT_PHRASE = "陪我聊会天";
    public static final String ENTER_CHAT_REPLY = "好呀，想聊什么？";
    public static final String EXIT_CHAT_REPLY = "好的，已退出闲聊";
    private static final int MAX_CHAT_SESSIONS = 1_000;
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(HybridBusinessChatSpeechProvider.class);
    private static final AtomicInteger WORKER = new AtomicInteger();
    private final ExecutorService asrWorkers = new ThreadPoolExecutor(
            8, 8, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), r -> {
                Thread thread = new Thread(r, "hybrid-route-asr-" + WORKER.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private static final Set<String> EXIT_PHRASES = Set.of(
            "退出闲聊", "结束闲聊", "不聊了", "先不聊了", "停止聊天", "结束聊天");

    private final AsrProvider asr;
    private final ClassicOnlineSpeechProvider businessDelegate;
    private final OnlineSpeechProvider chatSpeech;
    private final QwenOmniRealtimeChatProvider realtimeChat;
    private final com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher;
    /** Active chat domains, ordered by admission sequence for deterministic bounded eviction. */
    private final ConcurrentHashMap<String, Long> chatSessions = new ConcurrentHashMap<>();
    private final AtomicLong chatSequence = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** D06a 在途索引:复合键(主体/会话/轮次),消除跨设备同名轮次的登记冲突。 */
    private final com.autovoice.server.speechqwenomni.TurnIndex<OnlineSpeechResult> active =
            new com.autovoice.server.speechqwenomni.TurnIndex<>();

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech) {
        this(asr, businessLlm, chatSpeech, null);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech,
                                            QwenOmniRealtimeChatProvider realtimeChat) {
        this(asr, businessLlm, chatSpeech, realtimeChat,
                com.autovoice.server.businesscatalog.TravelGuideProvider.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech,
                                            QwenOmniRealtimeChatProvider realtimeChat,
                                            com.autovoice.server.businesscatalog.TravelGuideProvider travelGuide) {
        this(asr, businessLlm, chatSpeech, realtimeChat, travelGuide,
                com.autovoice.server.businesscatalog.context.LocationContextEnricher.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
            OnlineSpeechProvider chatSpeech,
            QwenOmniRealtimeChatProvider realtimeChat,
            com.autovoice.server.businesscatalog.TravelGuideProvider travelGuide,
            com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher) {
        this(asr, businessLlm, chatSpeech, realtimeChat, travelGuide, locationEnricher, com.autovoice.server.contracts.dialogue.BusinessDialogue.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
            OnlineSpeechProvider chatSpeech,
            QwenOmniRealtimeChatProvider realtimeChat,
            com.autovoice.server.businesscatalog.TravelGuideProvider travelGuide,
            com.autovoice.server.businesscatalog.context.LocationContextEnricher locationEnricher,
            com.autovoice.server.contracts.dialogue.BusinessDialogue businessDialogue) {
        this.asr = asr;
        this.businessDelegate = new ClassicOnlineSpeechProvider(
                asr,
                businessLlm,
                travelGuide == null ? com.autovoice.server.businesscatalog.TravelGuideProvider.NONE : travelGuide,
                locationEnricher == null ? com.autovoice.server.businesscatalog.context.LocationContextEnricher.NONE : locationEnricher,
                java.util.Objects.requireNonNull(businessDialogue, "businessDialogue"));
        this.chatSpeech = chatSpeech;
        this.realtimeChat = realtimeChat;
        this.locationEnricher = locationEnricher == null
                ? com.autovoice.server.businesscatalog.context.LocationContextEnricher.NONE : locationEnricher;
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(byte[] pcm16k, SessionContext context,
                                                          String utteranceId) {
        return process(pcm16k, context, utteranceId, OnlineAudioSink.NOOP, OnlineAsrSink.NOOP);
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> process(byte[] pcm16k, SessionContext context,
                                                          String utteranceId,
                                                          OnlineAudioSink audioSink,
                                                          OnlineAsrSink asrSink) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("hybrid provider is closed"));
        }
        if (isChatting(context)) {
            return track(context, utteranceId, audioSink, processChat(pcm16k, context, utteranceId, audioSink, null));
        }
        AtomicReference<CompletableFuture<?>> stage = new AtomicReference<>();
        CompletableFuture<OnlineSpeechResult> out = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                if (!super.cancel(mayInterruptIfRunning)) return false;
                CompletableFuture<?> running = stage.getAndSet(null);
                if (running != null) running.cancel(mayInterruptIfRunning);
                return true;
            }
        };
        CompletableFuture<String> transcript;
        try {
            transcript = CompletableFuture.supplyAsync(() -> {
                var ticket = OperationSink.stages(audioSink).reserve(ProviderPricing.ASR);
                String text = asr.transcribe(pcm16k, context);
                if (text != null && !text.isBlank()) ticket.settle(ProviderPricing.fixed(ProviderPricing.ASR));
                return text == null ? "" : text.trim();
            }, asrWorkers);
        } catch (java.util.concurrent.RejectedExecutionException error) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("hybrid ASR workers overloaded", error));
        }
        stage.set(transcript);
        transcript.whenComplete((text, asrError) -> {
            // D06c:sink/route 同步异常必须让 out 进入终态,不得泄入无人消费的回调 Future
            try {
                if (asrError != null) {
                    asrSink.onError(asrError);
                    out.completeExceptionally(asrError);
                    return;
                }
                if (text.isBlank()) {
                    out.completeExceptionally(new IllegalStateException("ASR returned blank text"));
                    return;
                }
                asrSink.onTurnEstablished();
                asrSink.onResult(text, true);
                CompletableFuture<OnlineSpeechResult> routed = route(
                        context, utteranceId, text, text, audioSink);
                stage.set(routed);
                if (out.isCancelled() && stage.compareAndSet(routed, null)) routed.cancel(true);
                routed.whenComplete((result, error) -> {
                    if (error != null) out.completeExceptionally(error);
                    else out.complete(result);
                });
            } catch (Throwable syncError) {
                out.completeExceptionally(syncError);
            }
        });
        return track(context, utteranceId, audioSink, out);
    }

    @Override
    public OnlineSpeechStream openStream(SessionContext context, String utteranceId,
                                         OnlineAudioSink audioSink, OnlineAsrSink asrSink) {
        if (closed.get()) throw new IllegalStateException("hybrid provider is closed");
        if (isChatting(context) || !(asr instanceof StreamingAsrProvider streaming)) {
            return null;
        }
        var ticket = OperationSink.stages(audioSink).reserve(ProviderPricing.ASR);
        StreamingAsrSession session = streaming.start(context, asrSink);
        return new OperationSink.Stream() {
            @Override public synchronized void append(byte[] chunk) {
                if (chunk == null || chunk.length == 0) return;
                session.append(chunk);
            }
            @Override public CompletableFuture<OnlineSpeechResult> finish(OperationSink documents) {
                OnlineAudioSink output = documents == null ? audioSink : documents;
                return session.finishWithin(streaming.finishTimeoutMs(), TimeUnit.MILLISECONDS)
                        .thenCompose(text -> {
                    if (text == null || text.isBlank()) {
                        return CompletableFuture.failedFuture(new IllegalStateException("ASR returned blank text"));
                    }
                    ticket.settle(ProviderPricing.fixed(ProviderPricing.ASR));
                    return track(context, utteranceId, output, route(
                            context, utteranceId, text.trim(), text.trim(), output));
                });
            }
            @Override public void cancel() { session.cancel(); }
        };
    }

    private CompletableFuture<OnlineSpeechResult> track(
            SessionContext context, String utteranceId, OnlineAudioSink sink, CompletableFuture<OnlineSpeechResult> future) {
        if (utteranceId != null && !utteranceId.isBlank() && !future.isDone()) {
            active.put(requestKey(context, utteranceId), future);
        }
        OperationSink.bindFuture(sink, future);
        if (closed.get()) future.cancel(true);
        return future;
    }

    /** D06a:主体取会话所有者(鉴权开启时为设备标识),会话取逻辑会话 ID。 */
    private static com.autovoice.server.speechqwenomni.RequestKey requestKey(
            SessionContext context, String utteranceId) {
        String owner = context == null ? "" : context.owner();
        String session = context == null ? "" : context.sessionId();
        return com.autovoice.server.speechqwenomni.RequestKey.of(
                owner == null ? "" : owner, session == null ? "" : session,
                utteranceId == null ? "" : utteranceId, "");
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> processText(
            String text, SessionContext context, String utteranceId) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("hybrid provider is closed"));
        }
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("text input is blank"));
        }
        if (isChatting(context)) {
            return CompletableFuture.failedFuture(new IllegalStateException("realtime chat domain is active"));
        }
        return processText(text, context, utteranceId, OnlineAudioSink.NOOP);
    }

    @Override
    public CompletableFuture<OnlineSpeechResult> processText(
            String text, SessionContext context, String utteranceId, OnlineAudioSink sink) {
        if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("hybrid provider is closed"));
        if (text == null || text.isBlank()) return CompletableFuture.failedFuture(new IllegalArgumentException("text input is blank"));
        if (isChatting(context)) return CompletableFuture.failedFuture(new IllegalStateException("realtime chat domain is active"));
        return track(context, utteranceId, sink, route(context, utteranceId, text, "", sink));
    }

    private CompletableFuture<OnlineSpeechResult> route(SessionContext context,
                                                         String utteranceId, String transcript,
                                                         String asrText, OnlineAudioSink sink) {
        if (!OperationSink.stages(sink).tryStart()) return OperationSink.revoked();
        String key = context == null || context.sessionId() == null ? "" : context.sessionId();
        String normalized = normalize(transcript);
        var dialogueControl = DialogueControlNlu.reply(transcript, utteranceId);
        if (dialogueControl.isPresent()) {
            return CompletableFuture.completedFuture(new OnlineSpeechResult(
                    dialogueControl.get(), asrText));
        }
        if (isExit(normalized)) {
            var exited = new AtomicBoolean();
            if (!OperationSink.commit(sink, () -> exited.set(chatSessions.remove(key) != null))) {
                return OperationSink.revoked();
            }
            if (exited.get()) return CompletableFuture.completedFuture(
                    new OnlineSpeechResult(Reply.ofText(EXIT_CHAT_REPLY), asrText));
        }
        if (isEnter(normalized)) {
            if (!OperationSink.commit(sink, () -> enterChatSession(key))) return OperationSink.revoked();
            // 入口只切域，不再调用普通 qwen3.5-omni-plus HTTP 模型。客户端收到控制意图后
            // 立即建立 qwen3.5-omni-plus-realtime 长会话，后续音频全走该连接。
            return CompletableFuture.completedFuture(new OnlineSpeechResult(
                    Reply.ofAction(enterChatIntent(), ENTER_CHAT_REPLY), asrText));
        }
        return businessDelegate.completeBusinessText(transcript, context, utteranceId, asrText, sink);
    }

    private CompletableFuture<OnlineSpeechResult> processChat(
            byte[] pcm16k, SessionContext context, String utteranceId,
            OnlineAudioSink audioSink, Intent forcedIntent) {
        var gate = OperationSink.stages(audioSink);
        if (!gate.tryStart()) return OperationSink.revoked();
        return locationEnricher.then(context, gate,
                enriched -> processEnrichedChat(pcm16k, enriched, utteranceId, audioSink, forcedIntent));
    }

    private CompletableFuture<OnlineSpeechResult> processEnrichedChat(
            byte[] pcm16k, SessionContext context, String utteranceId,
            OnlineAudioSink audioSink, Intent forcedIntent) {
        OnlineAudioSink controlled = controlSink(audioSink, forcedIntent, context);
        if (!OperationSink.stages(audioSink).tryStart()) return OperationSink.revoked();
        var source = chatSpeech.process(pcm16k, context, utteranceId, controlled);
        var mapped = source.thenApply(result -> {
            Reply reply = forcedIntent == null ? result.reply() : withIntent(result.reply(), forcedIntent);
            if (isConversationIntent(reply.intent(), "exit_chat")) {
                OperationSink.commit(audioSink, () -> chatSessions.remove(sessionKey(context)));
            }
            return new OnlineSpeechResult(reply, "");
        });
        mapped.whenComplete((value, error) -> {
            if (mapped.isCancelled()) source.cancel(true);
        });
        return mapped;
    }

    private OnlineAudioSink controlSink(OnlineAudioSink downstream, Intent forcedIntent,
                                        SessionContext context) {
        OnlineAudioSink sink = downstream == null ? OnlineAudioSink.NOOP : downstream;
        return new OperationSink.StageSource() {
            @Override public StageGate stages() { return OperationSink.stages(sink); }
            @Override public void onStart(int rate, int channels, String encoding) {
                sink.onStart(rate, channels, encoding);
            }
            @Override public void onChunk(byte[] pcm) { sink.onChunk(pcm); }
            @Override public void onReplyText(String text, boolean isFinal) {
                sink.onReplyText(text, isFinal);
            }
            @Override public void onComplete(String text, Intent intent, String asrText) {
                Intent control = forcedIntent == null ? intent : forcedIntent;
                if (isConversationIntent(control, "exit_chat")) {
                    // 流结束事件发出前先解除服务端锁域；下一段立即恢复业务链。
                    OperationSink.commit(sink, () -> chatSessions.remove(sessionKey(context)));
                }
                sink.onComplete(text, control, "");
            }
            @Override public void onError(Throwable error) { sink.onError(error); }
        };
    }

    private static Reply withIntent(Reply reply, Intent intent) {
        if ("audio".equals(reply.kind())) {
            return Reply.ofAudio(reply.mime(), reply.data(), reply.speakText(), intent);
        }
        String text = reply.speakText() == null ? reply.text() : reply.speakText();
        return Reply.ofAction(intent, text == null ? "" : text);
    }

    private static Intent enterChatIntent() {
        return Intent.of("1.0", "conversation", "enter_chat", java.util.Map.of(), 1.0,
                "hybrid-chat-router", null);
    }

    private static boolean isConversationIntent(Intent intent, String action) {
        return intent != null && "conversation".equals(intent.domain()) && action.equals(intent.intent());
    }

    private static String sessionKey(SessionContext context) {
        return context == null || context.sessionId() == null ? "" : context.sessionId();
    }

    private static boolean isEnter(String text) {
        return text.contains(ENTER_CHAT_PHRASE) || text.contains("陪我聊聊天")
                || text.contains("进入闲聊");
    }

    private static boolean isExit(String text) {
        return EXIT_PHRASES.stream().anyMatch(text::contains);
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s，。！？、,.!?;；:：]", "");
    }

    boolean isChatting(SessionContext context) {
        return chatSessions.containsKey(sessionKey(context));
    }

    private synchronized void enterChatSession(String key) {
        if (!chatSessions.containsKey(key) && chatSessions.size() >= MAX_CHAT_SESSIONS) {
            chatSessions.entrySet().stream()
                    .min(java.util.Comparator.comparingLong(Map.Entry<String, Long>::getValue)
                            .thenComparing(Map.Entry::getKey))
                    .ifPresent(entry -> chatSessions.remove(entry.getKey(), entry.getValue()));
        }
        chatSessions.put(key, chatSequence.incrementAndGet());
    }

    @Override
    public RealtimeChatSession openRealtimeChat(SessionContext context, RealtimeChatSink sink) {
        if (!isChatting(context)) {
            throw new IllegalStateException("session is not in chat domain");
        }
        if (realtimeChat == null) {
            throw new IllegalStateException("Qwen Realtime chat is not configured");
        }
        RealtimeChatSink controlled = new RealtimeChatSink() {
            @Override public boolean metered() { return sink.metered(); }
            @Override public com.autovoice.server.contracts.AttemptTicket reserveResponse() {
                return sink.reserveResponse();
            }
            @Override public void onUserTranscript(String text, boolean isFinal) {
                sink.onUserTranscript(text, isFinal);
            }
            @Override public void onUserSpeechStarted() { sink.onUserSpeechStarted(); }
            @Override public void onStart(int rate, int channels, String encoding) {
                sink.onStart(rate, channels, encoding);
            }
            @Override public void onChunk(byte[] pcm) { sink.onChunk(pcm); }
            @Override public void onReplyText(String text, boolean isFinal) {
                sink.onReplyText(text, isFinal);
            }
            @Override public void onComplete(String text, Intent intent, String asrText) {
                if (isConversationIntent(intent, "exit_chat")) {
                    chatSessions.remove(sessionKey(context));
                }
                sink.onComplete(text, intent, "");
            }
            @Override public void onError(Throwable error) { sink.onError(error); }
            @Override public void onSessionClosed(Throwable error) { sink.onSessionClosed(error); }
        };
        return realtimeChat.open(context, controlled);
    }

    @Override public String id() { return "deepseek-business+qwen-omni-chat"; }

    @Override public long minimumTurnTimeoutMs() { return chatSpeech.minimumTurnTimeoutMs(); }

    @Override public void cancel(String utteranceId) {
        cancel(null, utteranceId);
    }

    @Override public void cancel(SessionContext context, String utteranceId) {
        if (utteranceId == null) return;
        if (context != null) {
            active.cancelTurn(context.owner(), context.sessionId(), utteranceId);
        } else {
            active.cancelTurn(utteranceId);
        }
        businessDelegate.cancel(context, utteranceId);
    }

    @Override public void admitTravel(SessionContext context, String utteranceId) {
        businessDelegate.admitTravel(context, utteranceId);
    }

    /** Application-owned router closes its private ASR workers and the composed Qwen HTTP provider. */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        active.cancelAll();
        chatSessions.clear();
        asrWorkers.shutdownNow();
        if (chatSpeech instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception error) {
                throw new IllegalStateException("failed to close chat speech provider", error);
            }
        }
    }
}
