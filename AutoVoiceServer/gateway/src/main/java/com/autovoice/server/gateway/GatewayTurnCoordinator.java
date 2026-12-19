package com.autovoice.server.gateway;

import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineSpeechResult;
import com.autovoice.server.contracts.OnlineSpeechStream;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.safety.ContentSafety;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.WebSocketSession;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 轮次协调：轮次槽（每连接一处理一候选）、{@link TurnOutputPermit}、候选准入与取消、
 * 段处理工作线程以及网关排空闸门。
 *
 * <p>audio_start 只建立识别候选；只有 ASR 最终结果、turn_commit 或显式 text_request
 * 才能通过 {@link #commitCandidate} 替换当前在途轮。取消只撤销本轮输出资格，不取消
 * 上游识别/仲裁候选。排空闸门统计在途段处理并拒绝排空期间的新连接（由握手协作者读取）。</p>
 */
final class GatewayTurnCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayTurnCoordinator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TURN_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(2);

    private final GatewayDownlink downlink;
    private final OnlineSpeechProvider online;
    private final NluService nlu;
    private final GatewayTextEndpoint textEndpoint;
    private final GatewayStreamEndpoint streams;
    private final GatewayHandshakeHandler connections;
    private final GatewayDialogueEndpoint dialogueEndpoint;
    private final BusinessDialogue businessDialogue;
    private final GatewayInputContext inputContext;
    private final ScheduledExecutorService scheduler;
    private final TelemetryRecorder recorder;
    private final long safetyTimeoutMs;
    private final long nluGraceMs;
    private final int maxAudioBytes;

    /** D12a 排空闸门:排空期间拒绝新连接;在途工作计数用于排空判定。 */
    private volatile boolean draining;
    private volatile long drainStartedAtMs;
    private final long drainTimeoutMs;
    private final AtomicInteger inFlightTurns = new AtomicInteger();

    /** Short-lived duplicate marker. Duplicate turns are rejected; business replies are never replayed. */
    private final ConcurrentMap<TurnKey, Long> completedTurns = new ConcurrentHashMap<>();
    /** Accepted explicit text IDs are never replayed, including after reconnect. */
    private final ConcurrentMap<TurnKey, Long> acceptedTextRequests = new ConcurrentHashMap<>();

    GatewayTurnCoordinator(GatewayDownlink downlink, OnlineSpeechProvider online, NluService nlu,
                           GatewayTextEndpoint textEndpoint, GatewayStreamEndpoint streams,
                           GatewayHandshakeHandler connections, GatewayDialogueEndpoint dialogueEndpoint,
                           BusinessDialogue businessDialogue, TelemetryRecorder recorder,
                           ScheduledExecutorService scheduler, long safetyTimeoutMs, long nluGraceMs,
                           long drainTimeoutMs, int maxAudioBytes) {
        this.downlink = downlink;
        this.online = online;
        this.nlu = nlu;
        this.textEndpoint = textEndpoint;
        this.streams = streams;
        this.connections = connections;
        this.dialogueEndpoint = dialogueEndpoint;
        this.businessDialogue = businessDialogue;
        this.inputContext = new GatewayInputContext(downlink, businessDialogue);
        this.recorder = recorder;
        this.scheduler = scheduler;
        this.safetyTimeoutMs = safetyTimeoutMs;
        this.nluGraceMs = nluGraceMs;
        this.drainTimeoutMs = drainTimeoutMs < 1 ? VoiceGatewayHandler.DEFAULT_DRAIN_TIMEOUT_MS : drainTimeoutMs;
        this.maxAudioBytes = maxAudioBytes < 1 ? VoiceGatewayHandler.DEFAULT_MAX_AUDIO_BYTES : maxAudioBytes;
    }

    /** D12a:进入排空——停止接入新连接,等待在途轮次结束(有期限)。 */
    void beginDraining() {
        draining = true;
        drainStartedAtMs = System.currentTimeMillis();
        LOG.info("gateway draining: {} in-flight turns", inFlightTurns.get());
    }

    /** D12a:排空是否完成(无在途,或超过排空期限)。 */
    boolean drainComplete() {
        if (!draining) {
            return false;
        }
        if (inFlightTurns.get() == 0) {
            return true;
        }
        return System.currentTimeMillis() - drainStartedAtMs >= drainTimeoutMs;
    }

    boolean isDraining() {
        return draining;
    }

    /** Bean 销毁第一步：停止接入新连接（不写排空日志，与历史关闭路径一致）。 */
    void stopAdmission() {
        draining = true;
    }

    /** Bean 销毁：释放全局重复轮标记。 */
    void close() {
        draining = true;
        completedTurns.clear();
        acceptedTextRequests.clear();
    }

    /** 二进制帧：优先交给实时聊天会话，否则累积到当前 audio_start 建立的 PCM 段。 */
    void onBinary(GatewayConnection st, ByteBuffer buf) {
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        if (st.realtimeChat.appendIfActive(bytes)) return;
        if (st.audioActive) {
            if ((long) st.pcm.size() + bytes.length > maxAudioBytes) {
                st.audioActive = false;
                st.pcm.reset();
                downlink.sendError(st.session, st.ctx, "AUDIO_TOO_LARGE",
                        "audio segment exceeds " + maxAudioBytes + " bytes", st.segmentId);
                return;
            }
            st.pcm.writeBytes(bytes);
            OnlineSpeechStream stream = st.onlineStream;
            if (stream != null) {
                try { stream.append(bytes); }
                catch (RuntimeException error) {
                    stream.cancel();
                    st.onlineStream = null;
                    LOG.warn("streaming ASR append failed; batch fallback on audio_end", error);
                }
            }
        }
    }

    /** audio_start：未握手不处理；开始累积，记录 utteranceId（优先采纳端侧值，缺失回退自增）与可选 segmentId。 */
    void onAudioStart(GatewayConnection st, Map<String, Object> payload) {
        if (st.ctx == null) {
            return; // 未收到合法 hello 前不处理后续音频
        }
        SessionContext context = inputContext.resolve(st, payload, false);
        if (context == null) return;
        st.audioActive = true;
        st.pcm.reset();
        String clientUtteranceId = payload.get("utteranceId") != null
                ? String.valueOf(payload.get("utteranceId")) : null;
        st.utteranceId = clientUtteranceId != null && !clientUtteranceId.isBlank()
                ? clientUtteranceId
                : "u-" + ++st.segmentSeq; // 兼容旧客户端：无 utteranceId 时回退自增
        st.segmentId = payload.get("segmentId") != null ? String.valueOf(payload.get("segmentId")) : null;
        st.activePermit = new TurnOutputPermit(st.utteranceId, st.segmentId);
        st.outputPermits.putIfAbsent(st.utteranceId, st.activePermit);
        st.turnOrder.putIfAbsent(st.utteranceId, st.nextTurnOrder.incrementAndGet());
        st.activeAsrTrace = new AsrTurnTrace(recorder, st.utteranceId, online.id(), com.autovoice.server.contracts.NavigationTurns.protects(context));
        context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, System.currentTimeMillis());
        if (!st.conversationScoped && !st.navigation.proposals() && !st.turnContext) st.ctx = context;
        context = streams.attachNews(st, context, st.activePermit);
        st.audioContext = context;
        LOG.info("audio_start_received recordId={} hasLocationContext={} hasCoordinates={} usableFix={}",
                st.utteranceId, payload.containsKey("locationContext"),
                payload.containsKey("latitude") && payload.containsKey("longitude"),
                com.autovoice.server.contracts.RequestLocation.nearbyLocation(context) != null);
        if (st.onlineStream != null) st.onlineStream.cancel();
        try {
            // The streaming provider may prepare a travel task before arbitration finishes.
            // Keep its document outlet, but never release answer audio/text before the gate.
            OnlineAudioSink documentSink = streams.streamSink(st.session, st, context, st.segmentId,
                    st.utteranceId, st.activePermit);
            st.onlineStream = online.openStream(context, st.utteranceId,
                    new OnlineAudioSink() {
                        @Override public void onDocument(String operation, String text) {
                            documentSink.onDocument(operation, text);
                        }
                    },
                    asrSink(st, context, st.utteranceId, st.segmentId,
                            st.activePermit, st.activeAsrTrace));
            if (st.onlineStream == null) {
                st.activeAsrTrace.useBatch("streaming_unsupported", null);
            }
        } catch (RuntimeException error) {
            st.onlineStream = null;
            st.activeAsrTrace.useBatch("streaming_start_failed", error);
            LOG.warn("streaming ASR start failed; batch fallback on audio_end", error);
        }
        // audio_start only creates a recognition candidate. VAD alone must not supersede the
        // currently processing business turn; ASR/semantic admission calls commitCandidate.
    }

    /**
     * audio_end（M2 异步化）：快照本段上下文（pcm/ctx/utteranceId/segmentId）提交到本连接
     * 串行工作线程，立即返回——WS 消息线程不被最长 safetyTimeoutMs 的处理占死。上一段处理中
     * 再收 audio_end 时保留一个候选段；只有候选经 ASR/语义准入后才作废旧轮。
     */
    void onAudioEnd(GatewayConnection st) {
        if (!st.audioActive || st.ctx == null) {
            return;
        }
        st.audioActive = false;
        byte[] pcm = st.pcm.toByteArray();
        SessionContext ctx = st.audioContext;
        st.audioContext = null;
        String utteranceId = st.utteranceId;
        String segmentId = st.segmentId;
        OnlineSpeechStream onlineStream = st.onlineStream;
        TurnOutputPermit outputPermit = st.activePermit;
        AsrTurnTrace asrTrace = st.activeAsrTrace;
        asrTrace.markFinish();
        st.onlineStream = null;
        SegmentWork work = new SegmentWork(
                pcm, ctx, utteranceId, segmentId, onlineStream, outputPermit, asrTrace, null);
        ConnectionTurnCoordinator.Offer offer = st.turns.offer(work);
        if (offer == ConnectionTurnCoordinator.Offer.START_NOW) {
            submitSegment(st, work);
        } else if (offer == ConnectionTurnCoordinator.Offer.REJECTED) {
            outputPermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            schedulePermitCleanup(st, outputPermit);
            if (onlineStream != null) onlineStream.cancel();
            downlink.sendError(st.session, st.ctx, "BUSY", "candidate queue is full", segmentId);
        }
    }

    /** 显式文本提交：独立于 audio/ASR，但共享本连接的轮次槽与输出许可。 */
    void onTextRequest(GatewayConnection st, Map<String, Object> payload) {
        WebSocketSession session = st.session;
        GatewayTextEndpoint.TextRequest request;
        try {
            request = textEndpoint.validate(payload, st.ctx);
        } catch (GatewayTextEndpoint.InvalidTextRequest error) {
            String requestId = stringValue(payload.get("requestId"));
            downlink.sendTextError(session, st.ctx, error.code(), error.getMessage(),
                    stringValue(payload.get("segmentId")),
                    requestId != null && requestId.length() <= 128 ? requestId : null);
            return;
        }
        SessionContext context = inputContext.resolve(st, payload, true);
        if (context == null) return;
        TurnKey key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), request.requestId());
        long now = System.currentTimeMillis();
        Long previous = acceptedTextRequests.putIfAbsent(key, now + TURN_CACHE_TTL_MS);
        if (previous != null) {
            downlink.sendTextError(session, context, "DUPLICATE_REQUEST",
                    "text request was already accepted and will not be replayed", request.segmentId(), request.requestId());
            return;
        }
        TurnOutputPermit permit = new TurnOutputPermit(request.utteranceId(), request.segmentId());
        if (st.outputPermits.putIfAbsent(request.utteranceId(), permit) != null) {
            acceptedTextRequests.remove(key);
            downlink.sendTextError(session, context, "DUPLICATE_TURN",
                    "utteranceId is already active", request.segmentId(), request.requestId());
            return;
        }
        st.turnOrder.putIfAbsent(request.utteranceId(), st.nextTurnOrder.incrementAndGet());
        context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, now);
        if (!st.conversationScoped && !st.navigation.proposals() && !st.turnContext) st.ctx = context;
        if (st.newsEnabled) context = streams.attachNews(st, context.withAttr("newsRequestId", request.requestId()), permit);
        SegmentWork work = new SegmentWork(new byte[0], context, request.utteranceId(),
                request.segmentId(), null, permit, null, request);
        ConnectionTurnCoordinator.Offer offer = st.turns.offer(work);
        if (offer == ConnectionTurnCoordinator.Offer.REJECTED) {
            st.outputPermits.remove(request.utteranceId(), permit);
            acceptedTextRequests.remove(key);
            downlink.sendTextError(session, context, "BUSY", "candidate queue is full",
                    request.segmentId(), request.requestId());
            return;
        }
        scheduler.schedule(() -> acceptedTextRequests.remove(key, now + TURN_CACHE_TTL_MS),
                TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS);
        // Explicit text is established input evidence; it needs no ASR/VAD signal.
        commitCandidate(st, request.utteranceId(), request.segmentId());
        if (offer == ConnectionTurnCoordinator.Offer.START_NOW) submitSegment(st, work);
    }

    /** Client-side ASR/NLU admission for providers whose evidence is established on the device. */
    void onTurnCommit(GatewayConnection st, Map<String, Object> payload) {
        String segmentId = String.valueOf(payload.get("segmentId"));
        String utteranceId = String.valueOf(payload.get("utteranceId"));
        commitCandidate(st, utteranceId, segmentId);
    }

    private void commitCandidate(GatewayConnection st, String utteranceId, String segmentId) {
        if (utteranceId == null || utteranceId.isBlank() || segmentId == null || segmentId.isBlank()) return;
        boolean activeCandidate = segmentId.equals(st.segmentId) && utteranceId.equals(st.utteranceId);
        if (!activeCandidate && !st.turns.ownsSegment(segmentId)) return;
        // A completed reply may still have an active travel stream. Revoke it only after this
        // candidate has valid ASR/text admission, never on VAD/audio_start alone.
        long candidateOrder = st.turnOrder.getOrDefault(utteranceId, 0L);
        st.outputPermits.forEach((oldId, permit) -> {
            if (st.turnOrder.getOrDefault(oldId, Long.MAX_VALUE) < candidateOrder
                    && permit.revoke(TurnOutputPermit.RevocationReason.SUPERSEDED)) {
                st.travelReady.remove(oldId);
                online.cancel(st.ctx, oldId);
            }
        });
        SegmentWork processing = st.turns.processing();
        if (processing == null || utteranceId.equals(processing.utteranceId())) return;
        processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.SUPERSEDED);
        online.cancel(processing.ctx(), processing.utteranceId());
        discardDecisions(st, processing.utteranceId());
    }

    void onCancelTurn(GatewayConnection st, Map<String, Object> payload) {
        String segmentId = String.valueOf(payload.get("segmentId"));
        st.outputPermits.forEach((oldId, permit) -> {
            if (segmentId.equals(permit.segmentId()) && permit.revoke(TurnOutputPermit.RevocationReason.CANCELLED)) {
                st.travelReady.remove(oldId);
                online.cancel(st.ctx, oldId);
            }
        });
        SegmentWork processing = st.turns.processing();
        if (processing != null && segmentId.equals(processing.segmentId())) {
            // 仅撤销输出权限并唤醒连接 worker；provider 与仲裁候选继续自然完成。
            processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            online.cancel(processing.ctx(), processing.utteranceId());
            discardDecisions(st, processing.utteranceId());
        } else if (st.turns.ownsSegment(segmentId)) {
            SegmentWork queued = st.turns.removeQueued(segmentId);
            if (queued != null) {
                queued.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                discardDecisions(st, queued.utteranceId());
                schedulePermitCleanup(st, queued.outputPermit());
                if (queued.inputStream() != null) {
                    try {
                        queued.inputStream().finish();
                    } catch (RuntimeException ignored) {
                        // Output is revoked; provider reports its own normal completion failure.
                    }
                }
            }
        } else if (segmentId.equals(st.segmentId)) {
            // 尚未提交的识别候选也只撤销输出；finish 是正常收尾，不是取消计算。
            if (st.activePermit != null) {
                st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                discardDecisions(st, st.activePermit.utteranceId());
                schedulePermitCleanup(st, st.activePermit);
            }
            if (st.onlineStream != null) {
                try {
                    st.onlineStream.finish();
                } catch (RuntimeException ignored) {
                    // Provider owns its normal failure path; output is already revoked.
                }
                st.onlineStream = null;
            }
            st.audioActive = false;
        }
    }

    /** 业务对话事件：仅撤销匹配任务的轮次输出，然后异步提交对话端点。 */
    void onDialogueEvent(GatewayConnection st, Map<String, Object> payload) {
        if(st.ctx==null || !st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session,st.ctx,"BAD_SESSION","event session does not match connection",null);return;
        }
        if(!st.dialogueNegotiated){downlink.sendError(st.session,st.ctx,"UNSUPPORTED_CAPABILITY","business dialogue not negotiated",null);return;}
        SessionContext context = st.conversationScoped ? st.activeConversation : st.ctx;
        if (st.conversationScoped ? context == null || !context.attrs().get("conversationId").equals(payload.get("conversationId"))
                : payload.containsKey("conversationId")) {
            downlink.sendError(st.session, st.ctx, "CONTEXT_MISSING", "event conversation is not active", null);
            return;
        }
        var fields = new LinkedHashMap<>(payload);
        fields.remove("conversationId");
        fields.put("sessionId", context.sessionId());
        var event=com.autovoice.server.contracts.DialogueEvent.parse(fields);
        synchronized(st.dialogueGate) {
            if(st.closed)return;
            if(event.event()==com.autovoice.server.contracts.DialogueEvent.Type.CLOSE) {
                SegmentWork processing=st.turns.processing(), queued=st.turns.queued();
                if(processing!=null && matchesBusinessTask(processing.ctx(),event))processing.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                if(queued!=null && matchesBusinessTask(queued.ctx(),event))queued.outputPermit().revoke(TurnOutputPermit.RevocationReason.CANCELLED);
                if(st.activePermit!=null && matchesBusinessTask(st.audioContext,event))st.activePermit.revoke(TurnOutputPermit.RevocationReason.CANCELLED);
            }
            dialogueEndpoint.request(st.session,context,event,st.dialoguePending,st.dialogueGate,
                    ()->connections.isCurrent(st) && !st.closed && st.dialogueNegotiated && st.session.isOpen()
                            && (!st.conversationScoped || st.activeConversation == context));
        }
    }

    private static boolean matchesBusinessTask(SessionContext context, com.autovoice.server.contracts.DialogueEvent event) {
        return context!=null && context.sessionId().equals(event.sessionId()) && context.attrs().get(BusinessDialogue.ATTR_CONTEXT)
                instanceof com.autovoice.server.contracts.BusinessContext input
                && input.businessTaskId().equals(event.businessTaskId()) && input.businessRevision()==event.baseRevision();
    }

    private void submitSegment(GatewayConnection st, SegmentWork work) {
        st.connExecutor.submit(() -> processSegment(st, work));
    }

    /**
     * 工作线程执行段处理：只读快照（不回写 GatewayConnection——audioActive 由 onAudioEnd 同步管），
     * 发送走任务线程 session.sendMessage（Spring WS 线程安全）。handleSegment 返回后本段决策事件
     * 已全部入队（arbiter 胜方恒先 sink.log 后 complete，迟到者被 CAS 拒绝），drain 无竞态。
     */
    private void processSegment(GatewayConnection st, SegmentWork work) {
        WebSocketSession session = st.session;
        byte[] pcm = work.pcm();
        SessionContext ctx = work.ctx();
        String utteranceId = work.utteranceId();
        String segmentId = work.segmentId();
        OnlineSpeechStream inputStream = work.inputStream();
        boolean inFlightStarted = false; // D12a:排空计数标志(与 increment 配对递减)
        try {
            if (pcm.length == 0 && work.textRequest() == null) {
                if (inputStream != null) inputStream.cancel();
                return;
            }
            inFlightTurns.incrementAndGet(); // D12a:在途轮次计数(排空判定)
            inFlightStarted = true;
            TurnKey turnKey = new TurnKey(st.deviceId != null ? st.deviceId : ctx.sessionId(), utteranceId);
            Long completedUntil = completedTurns.get(turnKey);
            if (completedUntil != null && completedUntil > System.currentTimeMillis()) {
                if (inputStream != null) inputStream.cancel();
                if (work.outputPermit().allowsOutput()) {
                    if (work.textRequest() != null) {
                        downlink.sendTextError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed",
                                segmentId, work.textRequest().requestId());
                    } else {
                        downlink.sendError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed", segmentId);
                    }
                }
                return;
            }
            if (completedUntil != null) completedTurns.remove(turnKey, completedUntil);
            SegmentPipeline.SegmentResult result;
            try {
                if (work.textRequest() != null) {
                    result = textEndpoint.process(work.textRequest(), ctx,
                            work.outputPermit().revoked(),
                            streams.streamSink(session, st, ctx, segmentId, utteranceId, work.outputPermit()), nlu, st.arbiter);
                } else {
                    CompletableFuture<OnlineSpeechResult> onlineCandidate = null;
                    if (inputStream != null) {
                        try {
                            CompletableFuture<OnlineSpeechResult> streamed = inputStream.finish();
                            streamed.whenComplete((value, error) -> {
                                if (error != null) work.asrTrace().onFailure(error);
                            });
                            onlineCandidate = streamed;
                        }
                        catch (RuntimeException error) {
                            work.asrTrace().onFailure(error);
                            LOG.warn("streaming ASR finish failed; turn will not be replayed as batch", error);
                            onlineCandidate = CompletableFuture.failedFuture(error);
                        }
                    }
                    result = st.pipeline.handleSegment(pcm, ctx, utteranceId, segmentId,
                            streams.streamSink(session, st, ctx, segmentId, utteranceId, work.outputPermit()),
                            asrSink(st, ctx, utteranceId, segmentId,
                                    work.outputPermit(), work.asrTrace()),
                            onlineCandidate, work.outputPermit().revoked(), work.asrTrace().transcript);
                }
            } catch (RuntimeException e) {
                if (work.textRequest() != null) {
                    LOG.warn("text request failed: segment={}", segmentId, e);
                    if (work.outputPermit().allowsOutput()) {
                        downlink.sendTextError(session, ctx, "TEXT_PROCESS_FAILED",
                                "text request failed", segmentId, work.textRequest().requestId());
                    }
                    return;
                }
                // 防御：pipeline 保证不抛异常；意外失败仍走兜底话术
                result = new SegmentPipeline.SegmentResult(null, SegmentPipeline.FALLBACK_TEXT, null, null);
            }
            if (result == null || !work.outputPermit().allowsOutput()) {
                // 会话层已撤销输出：不缓存、不下发决策、不回复；候选仍自然完成。
                drainDecisions(session, st, utteranceId, false);
                return;
            }
            if (!result.traditionalNlu() && result.audio() == null && !result.streamed() && blockedResult(result, ctx)) {
                online.cancel(ctx, utteranceId);
                result = SegmentPipeline.refusal();
            }
            if (GatewayNavigationGuards.navigation(result.intent())
                    || GatewayNavigationGuards.retired(result.dialogue())
                    || st.navigation.proposals() && result.dialogue() != null) {
                result = GatewayNavigationGuards.readOnly(result);
            }
            if (result.intent() != null && result.actionId() == null) {
                // Compatibility-only correlation ID for older clients. Current clients authorize
                // execution from their current-turn gate; this ID is not persisted or replayed.
                result = result.withActionId(UUID.randomUUID().toString(), 0L);
            }
            long completedUntilMs = System.currentTimeMillis() + TURN_CACHE_TTL_MS;
            completedTurns.put(turnKey, completedUntilMs);
            scheduler.schedule(() -> completedTurns.remove(turnKey, completedUntilMs),
                    TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS);
            drainDecisions(session, st, utteranceId, true);
            if (result.navigation() != null) {
                var proposal = result.navigation();
                work.outputPermit().admit(() -> {
                    if (!connections.isCurrent(st) || st.closed) return;
                    if (!st.navigation.proposals()) {
                        downlink.sendError(session,ctx,"UNSUPPORTED_CAPABILITY","proposal not negotiated",segmentId);
                        return;
                    }
                    downlink.sendNavigation(session,ctx,proposal,segmentId,
                            work.textRequest() == null ? null : work.textRequest().requestId(),inputStream != null);
                });
                return;
            }
            if (!result.streamed() && work.outputPermit().allowsOutput()) {
                if (result.dialogue() != null) {
                    var admittedResult = result;
                    synchronized (st.dialogueGate) {
                        work.outputPermit().admit(() -> {
                            if (connections.isCurrent(st) && !st.closed && st.dialogueNegotiated
                                    && businessDialogue.stage(ctx, admittedResult.dialogue())) {
                                downlink.sendReply(session, admittedResult, segmentId,
                                        work.textRequest() == null ? null : work.textRequest().requestId(), ctx);
                            }
                        });
                    }
                    return;
                }
                if(!work.outputPermit().allowsOutput()
                        || !connections.isCurrent(st) || st.closed)return;
                result = streams.prepareDelivery(st, ctx, utteranceId, segmentId, result, work.outputPermit());
                downlink.sendReply(session, result, segmentId,
                        work.textRequest() == null ? null : work.textRequest().requestId(), ctx);
            }
        } finally {
            if (inFlightStarted) {
                inFlightTurns.updateAndGet(current -> Math.max(0, current - 1));
            }
            schedulePermitCleanup(st, work.outputPermit());
            SegmentWork next = st.turns.complete(work);
            if (next != null) submitSegment(st, next);
        }
    }

    /** Decision events are turn-owned; a newer audio_start must not clear or inherit another turn's log. */
    private void drainDecisions(WebSocketSession session, GatewayConnection st,
                                String utteranceId, boolean emit) {
        for (DecisionEntry entry : st.pendingDecisions) {
            if (!Objects.equals(utteranceId, entry.utteranceId()) || !st.pendingDecisions.remove(entry)) continue;
            if (emit) {
                downlink.send(session, "decision", MAPPER.convertValue(entry,
                        new TypeReference<Map<String, Object>>() {}));
            }
        }
    }

    private static void discardDecisions(GatewayConnection st, String utteranceId) {
        st.pendingDecisions.removeIf(entry -> Objects.equals(utteranceId, entry.utteranceId()));
    }

    private void schedulePermitCleanup(GatewayConnection st, TurnOutputPermit permit) {
        if (permit == null || permit.utteranceId() == null) return;
        long delayMs = Math.max(120_000, safetyTimeoutMs + nluGraceMs + 1000);
        // A closed connection can otherwise keep its entire socket alive for the two-minute TTL.
        var pendingState = new java.lang.ref.WeakReference<>(st);
        var pendingPermit = new java.lang.ref.WeakReference<>(permit);
        scheduler.schedule(() -> {
            var active = pendingState.get();
            var expected = pendingPermit.get();
            if (active != null && expected != null && active.outputPermits.remove(expected.utteranceId(), expected)) {
                active.turnOrder.remove(expected.utteranceId());
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static boolean blockedResult(SegmentPipeline.SegmentResult result, SessionContext ctx) {
        if (ContentSafety.REFUSAL.equals(result.text()) || ContentSafety.REFUSAL.equals(result.speakText())
                || ContentSafety.blockedInput(result.asrText(), ctx)
                || ContentSafety.blocked("display", result.text())
                || ContentSafety.blocked("speech", result.speakText())
                || ContentSafety.blockedPayload(result.intent())
                || ContentSafety.blockedPayload(result.dialogue())) return true;
        if (result.text() == null || !Reply.supportsMarkdown(ctx)) return false;
        String spoken = result.speakText() == null ? result.text() : result.speakText();
        return ContentSafety.blocked("markdown", MarkdownSpeech.plain(spoken));
    }

    /** ASR/PGS 旁路：不经过语义仲裁门，识别一出字就下发；仅拦截取消/过期轮。 */
    private OnlineAsrSink asrSink(GatewayConnection st, SessionContext context,
                                  String utteranceId, String segmentId,
                                  TurnOutputPermit outputPermit, AsrTurnTrace asrTrace) {
        return new OnlineAsrSink() {
            private final AtomicBoolean turnEstablishedSent = new AtomicBoolean();

            private boolean active() {
                return segmentId != null && (segmentId.equals(st.segmentId)
                        || st.turns.ownsSegment(segmentId))
                        && outputPermit.allowsOutput();
            }

            @Override public void onTurnEstablished() {
                if (!active() || !turnEstablishedSent.compareAndSet(false, true)) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(st.session, "asr_turn_started", payload);
            }

            @Override public void onResult(String text, boolean isFinal) {
                // Feed cloud NLU independently of what is safe to echo or log.
                if (isFinal && text != null && !text.isBlank()) asrTrace.transcript.complete(text);
                if (ContentSafety.blockedInput(text, context)) {
                    if (isFinal) {
                        if (active()) commitCandidate(st, utteranceId, segmentId);
                    }
                    return;
                }
                asrTrace.onResult(text, isFinal);
                if (!active() || text == null || (isFinal && text.isBlank())) return;
                if (isFinal) commitCandidate(st, utteranceId, segmentId);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("text", text);
                payload.put("isFinal", isFinal);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(st.session, "asr_partial", payload);
            }

            @Override public void onError(Throwable error) {
                asrTrace.onFailure(error);
            }
        };
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }

    private record TurnKey(String ownerId, String utteranceId) {}

    record SegmentWork(byte[] pcm, SessionContext ctx, String utteranceId, String segmentId,
                       OnlineSpeechStream inputStream, TurnOutputPermit outputPermit,
                       AsrTurnTrace asrTrace, GatewayTextEndpoint.TextRequest textRequest)
            implements ConnectionTurnCoordinator.WorkIdentity {}
}
