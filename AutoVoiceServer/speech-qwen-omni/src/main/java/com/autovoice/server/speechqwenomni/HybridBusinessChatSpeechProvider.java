package com.autovoice.server.speechqwenomni;

import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.DialogueControlNlu;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.NavigationDialog;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineSpeechResult;
import com.autovoice.server.contracts.OnlineSpeechStream;
import com.autovoice.server.contracts.OnlineTextProvider;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.RequestLocation;
import com.autovoice.server.contracts.RealtimeChatProvider;
import com.autovoice.server.contracts.RealtimeChatSession;
import com.autovoice.server.contracts.RealtimeChatSink;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StreamingAsrProvider;
import com.autovoice.server.contracts.StreamingAsrSession;
import com.autovoice.server.contracts.Intent;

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
    private final LlmProvider businessLlm;
    private final OnlineSpeechProvider chatSpeech;
    private final QwenOmniRealtimeChatProvider realtimeChat;
    private final NavigationDialog navigationDialog;
    private final com.autovoice.server.contracts.BusinessDialogue businessDialogue;
    private final com.autovoice.server.contracts.LocationContextEnricher locationEnricher;
    private final com.autovoice.server.contracts.TravelGuideProvider travelGuide;
    /** Active chat domains, ordered by admission sequence for deterministic bounded eviction. */
    private final ConcurrentHashMap<String, Long> chatSessions = new ConcurrentHashMap<>();
    private final AtomicLong chatSequence = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** D06a 在途索引:复合键(主体/会话/轮次),消除跨设备同名轮次的登记冲突。 */
    private final com.autovoice.server.contracts.TurnIndex<OnlineSpeechResult> active =
            new com.autovoice.server.contracts.TurnIndex<>();

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech,
                                            NavigationDialog navigationDialog) {
        this(asr, businessLlm, chatSpeech, navigationDialog, null);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech,
                                            NavigationDialog navigationDialog,
                                            QwenOmniRealtimeChatProvider realtimeChat) {
        this(asr, businessLlm, chatSpeech, navigationDialog, realtimeChat,
                com.autovoice.server.contracts.TravelGuideProvider.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
                                            OnlineSpeechProvider chatSpeech,
                                            NavigationDialog navigationDialog,
                                            QwenOmniRealtimeChatProvider realtimeChat,
                                            com.autovoice.server.contracts.TravelGuideProvider travelGuide) {
        this(asr, businessLlm, chatSpeech, navigationDialog, realtimeChat, travelGuide,
                com.autovoice.server.contracts.LocationContextEnricher.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
            OnlineSpeechProvider chatSpeech, NavigationDialog navigationDialog,
            QwenOmniRealtimeChatProvider realtimeChat,
            com.autovoice.server.contracts.TravelGuideProvider travelGuide,
            com.autovoice.server.contracts.LocationContextEnricher locationEnricher) {
        this(asr, businessLlm, chatSpeech, navigationDialog, realtimeChat, travelGuide, locationEnricher, com.autovoice.server.contracts.BusinessDialogue.NONE);
    }

    public HybridBusinessChatSpeechProvider(AsrProvider asr, LlmProvider businessLlm,
            OnlineSpeechProvider chatSpeech, NavigationDialog navigationDialog,
            QwenOmniRealtimeChatProvider realtimeChat,
            com.autovoice.server.contracts.TravelGuideProvider travelGuide,
            com.autovoice.server.contracts.LocationContextEnricher locationEnricher,
            com.autovoice.server.contracts.BusinessDialogue businessDialogue) {
        this.businessDialogue = java.util.Objects.requireNonNull(businessDialogue, "businessDialogue");
        this.asr = asr;
        this.businessLlm = businessLlm;
        this.chatSpeech = chatSpeech;
        this.navigationDialog = navigationDialog;
        this.realtimeChat = realtimeChat;
        this.travelGuide = travelGuide;
        this.locationEnricher = locationEnricher;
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
            return track(context, utteranceId, processChat(pcm16k, context, utteranceId, audioSink, null));
        }
        AtomicReference<CompletableFuture<?>> stage = new AtomicReference<>();
        CompletableFuture<OnlineSpeechResult> out = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                CompletableFuture<?> running = stage.get();
                if (running != null) running.cancel(mayInterruptIfRunning);
                if (utteranceId != null) chatSpeech.cancel(utteranceId);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        CompletableFuture<String> transcript;
        try {
            transcript = CompletableFuture.supplyAsync(() -> {
                String text = asr.transcribe(pcm16k, context);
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
                routed.whenComplete((result, error) -> {
                    if (error != null) out.completeExceptionally(error);
                    else out.complete(result);
                });
            } catch (Throwable syncError) {
                out.completeExceptionally(syncError);
            }
        });
        if (utteranceId != null && !utteranceId.isBlank()) {
            active.put(requestKey(context, utteranceId), out);
        }
        return out;
    }

    @Override
    public OnlineSpeechStream openStream(SessionContext context, String utteranceId,
                                         OnlineAudioSink audioSink, OnlineAsrSink asrSink) {
        if (closed.get()) throw new IllegalStateException("hybrid provider is closed");
        if (isChatting(context) || !(asr instanceof StreamingAsrProvider streaming)) {
            return null;
        }
        StreamingAsrSession session = streaming.start(context, asrSink);
        return new OnlineSpeechStream() {
            @Override public synchronized void append(byte[] chunk) {
                if (chunk == null || chunk.length == 0) return;
                session.append(chunk);
            }
            @Override public CompletableFuture<OnlineSpeechResult> finish() {
                return session.finishWithin(streaming.finishTimeoutMs(), TimeUnit.MILLISECONDS)
                        .thenCompose(text -> {
                    if (text == null || text.isBlank()) {
                        return CompletableFuture.failedFuture(new IllegalStateException("ASR returned blank text"));
                    }
                    return track(context, utteranceId, route(
                            context, utteranceId, text.trim(), text.trim(), audioSink));
                });
            }
            @Override public void cancel() { session.cancel(); }
        };
    }

    private CompletableFuture<OnlineSpeechResult> track(
            SessionContext context, String utteranceId, CompletableFuture<OnlineSpeechResult> future) {
        if (utteranceId != null && !utteranceId.isBlank()) {
            active.put(requestKey(context, utteranceId), future);
        }
        return future;
    }

    /** D06a:主体取会话所有者(鉴权开启时为设备标识),会话取逻辑会话 ID。 */
    private static com.autovoice.server.contracts.RequestKey requestKey(
            SessionContext context, String utteranceId) {
        String owner = context == null ? "" : context.owner();
        String session = context == null ? "" : context.sessionId();
        return com.autovoice.server.contracts.RequestKey.of(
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
        return track(context, utteranceId, route(context, utteranceId, text, "", sink));
    }

    private CompletableFuture<OnlineSpeechResult> route(SessionContext context,
                                                         String utteranceId, String transcript,
                                                         String asrText, OnlineAudioSink sink) {
        String key = context == null || context.sessionId() == null ? "" : context.sessionId();
        String normalized = normalize(transcript);
        var dialogueControl = DialogueControlNlu.understand(transcript);
        if (dialogueControl.isPresent()) {
            return CompletableFuture.completedFuture(new OnlineSpeechResult(
                    Reply.ofAction(dialogueControl.get(), "好的，已退出当前对话"), asrText));
        }
        if (isExit(normalized) && chatSessions.remove(key) != null) {
            return CompletableFuture.completedFuture(
                    new OnlineSpeechResult(Reply.ofText(EXIT_CHAT_REPLY), asrText));
        }
        if (isEnter(normalized)) {
            enterChatSession(key);
            // 入口只切域，不再调用普通 qwen3.5-omni-plus HTTP 模型。客户端收到控制意图后
            // 立即建立 qwen3.5-omni-plus-realtime 长会话，后续音频全走该连接。
            return CompletableFuture.completedFuture(new OnlineSpeechResult(
                    Reply.ofAction(enterChatIntent(), ENTER_CHAT_REPLY), asrText));
        }
        return locationEnricher.then(context,
                enriched -> completeBusiness(enriched, utteranceId, transcript, asrText, sink));
    }

    private CompletableFuture<OnlineSpeechResult> completeBusiness(SessionContext context,
            String utteranceId, String transcript, String asrText, OnlineAudioSink sink) {
        var location = RequestLocation.from(context);
        LOG.info("business_location_context recordId={} input={} hasParsedFix={} nearbyAnchor={} referenceCity={}",
                utteranceId != null && utteranceId.matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                        ? utteranceId : "unavailable",
                asrText.isEmpty() ? "text" : "speech", location != null,
                RequestLocation.nearbyLocation(context) != null,
                location != null && location.referenceCity(System.currentTimeMillis()) != null);
        CompletableFuture<Reply> source = businessDialogue.complete(context, transcript, (fixed, input) ->
                navigationDialog.complete(fixed, input, () -> businessLlm.chat(input, fixed, utteranceId)));
        CompletableFuture<OnlineSpeechResult> out = new CompletableFuture<>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                source.cancel(mayInterruptIfRunning);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        source.whenComplete((reply, error) -> {
            if (error != null) out.completeExceptionally(error);
            else out.complete(new OnlineSpeechResult(
                    travelGuide.prepare(reply, transcript, context, utteranceId, sink), asrText));
        });
        return out;
    }

    private CompletableFuture<OnlineSpeechResult> processChat(
            byte[] pcm16k, SessionContext context, String utteranceId,
            OnlineAudioSink audioSink, Intent forcedIntent) {
        return locationEnricher.then(context,
                enriched -> processEnrichedChat(pcm16k, enriched, utteranceId, audioSink, forcedIntent));
    }

    private CompletableFuture<OnlineSpeechResult> processEnrichedChat(
            byte[] pcm16k, SessionContext context, String utteranceId,
            OnlineAudioSink audioSink, Intent forcedIntent) {
        OnlineAudioSink controlled = controlSink(audioSink, forcedIntent, context);
        return chatSpeech.process(pcm16k, context, utteranceId, controlled).thenApply(result -> {
            Reply reply = forcedIntent == null ? result.reply() : withIntent(result.reply(), forcedIntent);
            if (isConversationIntent(reply.intent(), "exit_chat")) {
                chatSessions.remove(sessionKey(context));
            }
            return new OnlineSpeechResult(reply, "");
        });
    }

    private OnlineAudioSink controlSink(OnlineAudioSink downstream, Intent forcedIntent,
                                        SessionContext context) {
        OnlineAudioSink sink = downstream == null ? OnlineAudioSink.NOOP : downstream;
        return new OnlineAudioSink() {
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
                    chatSessions.remove(sessionKey(context));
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
        active.cancelTurn(utteranceId);
        chatSpeech.cancel(utteranceId);
        travelGuide.cancel(context, utteranceId);
    }

    @Override public void admitTravel(SessionContext context, String utteranceId) {
        travelGuide.admit(context, utteranceId);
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
