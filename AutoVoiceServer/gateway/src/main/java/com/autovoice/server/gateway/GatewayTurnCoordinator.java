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
import java.util.concurrent.RejectedExecutionException;
import java.util.Map;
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
 * 才能通过 {@link #confirm} 替换当前在途轮。取消只撤销本轮输出资格，不取消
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

    // Provider cancellation has no epoch or segment. Only the last local owner of that
    // provider key may issue it, including when two sockets resume the same session.
    private record ProviderKey(String owner, String session, String utterance) {}
    private final ConcurrentMap<ProviderKey, Integer> providerOwners = new ConcurrentHashMap<>();

    private GatewayConnection.Owner claim(GatewayConnection st, TurnRef ref, SessionContext context,
                                          TurnOutputPermit permit, boolean legacy) {
        var key = new ProviderKey(context.owner(), context.sessionId(), permit.utteranceId());
        providerOwners.merge(key, 1, Integer::sum);
        var released = new AtomicBoolean();
        var completion = new TurnCompletion(st, ref, permit, downlink, legacy, () -> {
            if (!connections.isCurrent(st)) return;
            try { connections.remove(st.session); }
            finally { downlink.closePolicy(st.session, "turn delivery failed"); }
        });
        return new GatewayConnection.Owner(context, permit, completion, () -> released.compareAndSet(false, true)
                && providerOwners.computeIfPresent(key, (k, count) -> count == 1 ? null : count - 1) == null);
    }

    GatewayTurnCoordinator(GatewayDownlink downlink, OnlineSpeechProvider online, NluService nlu,
                           GatewayTextEndpoint textEndpoint, GatewayStreamEndpoint streams,
                           GatewayHandshakeHandler connections, GatewayDialogueEndpoint dialogueEndpoint,
                           BusinessDialogue businessDialogue, TelemetryRecorder recorder,
                           ScheduledExecutorService scheduler,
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
        if (st.audioActive && st.activePermit.allowsOutput()) {
            if ((long) st.pcm.size() + bytes.length > maxAudioBytes) {
                var owner = st.owners.get(st.capture);
                if (owner != null) owner.completion().error(() -> downlink.sendError(st.session, st.ctx,
                        "AUDIO_TOO_LARGE", "audio segment exceeds " + maxAudioBytes + " bytes", st.segmentId));
                abortCapture(st);
                return;
            }
            st.pcm.writeBytes(bytes);
            OnlineSpeechStream stream = st.onlineStream;
            if (stream != null) {
                try { stream.append(bytes); }
                catch (RuntimeException error) {
                    GatewayConnection.cancelStream(stream);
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
        String segment = stringValue(payload.get("segmentId"));
        String id = stringValue(payload.get("utteranceId"));
        if (!st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session, st.ctx, "BAD_SESSION", "session mismatch", segment);
            return;
        }
        if (!Integer.valueOf(16000).equals(payload.get("sampleRate"))
                || !Integer.valueOf(1).equals(payload.get("channels"))
                || !"pcm_s16le".equals(payload.get("encoding"))) {
            downlink.sendError(st.session, st.ctx, "INVALID_REQUEST", "unsupported audio format", segment);
            return;
        }
        if (payload.containsKey("segmentId") && (segment == null || segment.isBlank())
                || payload.containsKey("utteranceId") && (id == null || id.isBlank())) {
            downlink.sendError(st.session, st.ctx, "INVALID_REQUEST", "invalid audio identity", segment);
            return;
        }
        boolean legacy = id == null;
        if (legacy) id = "u-" + ++st.segmentSeq;
        if (completed(st, id)) {
            downlink.sendError(st.session, st.ctx, "DUPLICATE_TURN", "turn already completed", segment);
            return;
        }
        var resolved = inputContext.prepare(st, payload, false);
        if (resolved == null) return;
        SessionContext context = resolved.context();
        if (st.audioActive && st.capture != null && st.capture.utteranceId().equals(id)
                && segment != null && segment.equals(st.capture.segmentId())) {
            inputContext.settle(st, resolved, false);
            downlink.sendError(st.session, st.ctx, "DUPLICATE_TURN", "already recording", segment);
            return;
        }
        if (st.audioActive) abortCapture(st);
        var identity = new TurnAdmission.Identity(st.epoch, id, segment, null);
        context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, System.currentTimeMillis());
        TurnAdmission.Registration registration;
        synchronized (st.turns) {
            registration = st.turns.register(identity);
            if (registration.ref() != null) {
                context = streams.attachNews(st, context, registration.permit());
                st.owners.put(registration.ref(), claim(st, registration.ref(), context, registration.permit(), legacy));
            }
        }
        inputContext.settle(st, resolved, registration.ref() != null);
        if (registration.ref() == null) {
            String code = registration.decision() == TurnAdmission.Decision.BUSY ? "BUSY" : "DUPLICATE_TURN";
            downlink.sendError(st.session, st.ctx, code, "audio candidate rejected", segment);
            return;
        }
        st.audioActive = true;
        st.pcm.reset();
        st.utteranceId = id;
        st.segmentId = segment;
        st.capture = registration.ref();
        st.legacyCapture = legacy;
        st.activePermit = registration.permit();
        st.activeAsrTrace = new AsrTurnTrace(recorder, st.utteranceId, online.id(), com.autovoice.server.contracts.NavigationTurns.protects(context));
        if (!st.conversationScoped && !st.navigation.proposals() && !st.turnContext) st.ctx = context;
        st.audioContext = context;
        LOG.info("audio_start_received recordId={} hasLocationContext={} hasCoordinates={} usableFix={}",
                st.utteranceId, payload.containsKey("locationContext"),
                payload.containsKey("latitude") && payload.containsKey("longitude"),
                com.autovoice.server.contracts.RequestLocation.nearbyLocation(context) != null);
        try {
            // The streaming provider may prepare a travel task before arbitration finishes.
            // Keep its document outlet, but never release answer audio/text before the gate.
            OnlineAudioSink documentSink = streams.streamSink(st.session, st, context, st.capture, st.activePermit);
            st.onlineStream = online.openStream(context, st.utteranceId,
                    new OnlineAudioSink() {
                        @Override public void onDocument(String operation, String text) {
                            documentSink.onDocument(operation, text);
                        }
                    },
                    asrSink(st, context, st.capture,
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
        // currently processing business turn; ASR/semantic admission calls confirm.
    }

    /**
     * audio_end（M2 异步化）：快照本段上下文（pcm/ctx/utteranceId/segmentId）提交到本连接
     * 串行工作线程，立即返回——WS 消息线程不被最长 safetyTimeoutMs 的处理占死。上一段处理中
     * 再收 audio_end 时保留一个候选段；只有候选经 ASR/语义准入后才作废旧轮。
     */
    void onAudioEnd(GatewayConnection st, Map<String, Object> payload) {
        if (!st.audioActive || st.ctx == null) {
            return;
        }
        if (!st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session, st.ctx, "BAD_SESSION", "session mismatch", st.segmentId);
            return;
        }
        if (st.pcm.size() == 0) {
            abortCapture(st);
            return;
        }
        var ref = st.capture;
        boolean legacy = st.legacyCapture;
        st.activeAsrTrace.markFinish();
        var owner = st.owners.get(ref);
        if (owner == null) {
            // An already displaced recording can outlive its deduplication entry.
            var stream = st.onlineStream;
            clearCapture(st);
            finishStream(stream);
            return;
        }
        var deadline = TurnDeadline.start(st.safetyTimeoutMs, false, System::nanoTime);
        var work = new SegmentWork(ref, st.pcm.toByteArray(), st.audioContext, st.utteranceId,
                st.segmentId, st.onlineStream, st.activePermit, st.activeAsrTrace, null,
                owner.completion(), deadline);
        clearCapture(st);
        var pending = new Pending();
        pending.segment = work;
        TurnAdmission.Transition<Pending> change;
        synchronized (st.turns) {
            change = st.turns.offerAndConfirm(ref, pending, TurnAdmission.Evidence.NONE);
            if (change.ref() != null) arm(st, pending);
        }
        if (change.ref() == null) {
            // A displaced recording cannot re-enter arbitration. Existing streams finish
            // naturally. Legacy anonymous batch capture keeps its frozen recognition context.
            if (!st.closed && work.outputPermit().reason() == TurnOutputPermit.RevocationReason.SUPERSEDED) {
                if (work.inputStream() != null) {
                    finishStream(work.inputStream());
                } else if (legacy) {
                    try {
                        st.connExecutor.submit(() -> {
                            if (!st.closed) online.process(work.pcm(), work.ctx(), work.utteranceId());
                        });
                    } catch (RejectedExecutionException ignored) { /* connection closed */ }
                }
                return;
            }
            GatewayConnection.cancelStream(work.inputStream());
            return;
        }
        apply(st, change);
    }

    private static void clearCapture(GatewayConnection st) {
        st.audioActive = false;
        st.pcm.reset();
        st.audioContext = null;
        st.onlineStream = null;
        st.activePermit = null;
        st.capture = null;
        st.legacyCapture = false;
        st.activeAsrTrace = null;
    }

    private void abortCapture(GatewayConnection st) {
        var ref = st.capture;
        var stream = st.onlineStream;
        var owner = st.owners.get(ref);
        if (owner != null) owner.completion().discard();
        clearCapture(st);
        apply(st, st.turns.finish(ref, TurnAdmission.Outcome.CANCELLED));
        GatewayConnection.cancelStream(stream);
    }

    private boolean completed(GatewayConnection st, String id) {
        var key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), id);
        Long until = completedTurns.get(key);
        return until != null && until > System.nanoTime();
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
        var key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), request.requestId());
        long token = System.nanoTime();
        if (acceptedTextRequests.putIfAbsent(key, token) != null) {
            downlink.sendTextError(session, st.ctx, "DUPLICATE_REQUEST", "request already accepted",
                    request.segmentId(), request.requestId());
            return;
        }
        boolean accepted = false;
        try {
            if (completed(st, request.utteranceId())) {
                downlink.sendTextError(session, st.ctx, "DUPLICATE_TURN", "turn already completed",
                        request.segmentId(), request.requestId());
                return;
            }
            var resolved = inputContext.prepare(st, payload, true);
            if (resolved == null) return;
            SessionContext context = resolved.context();
            context = com.autovoice.server.contracts.RequestLocation.replace(context, payload, System.currentTimeMillis());
            var identity = new TurnAdmission.Identity(st.epoch, request.utteranceId(), request.segmentId(), request.requestId());
            var pending = new Pending();
            TurnAdmission.Transition<Pending> change;
            // Publish the exact work before a concurrent finish can promote this slot.
            synchronized (st.turns) {
                var deadline = TurnDeadline.start(st.safetyTimeoutMs, true, System::nanoTime);
                change = st.turns.offerText(identity, pending);
                accepted = change.ref() != null;
                if (accepted) {
                    if (st.newsEnabled) context = streams.attachNews(st,
                            context.withAttr("newsRequestId", request.requestId()), change.permit());
                    var owner = claim(st, change.ref(), context, change.permit(), false);
                    st.owners.put(change.ref(), owner);
                    pending.segment = new SegmentWork(change.ref(), new byte[0], context, request.utteranceId(),
                            request.segmentId(), null, change.permit(), null, request,
                            owner.completion(), deadline);
                    arm(st, pending);
                }
            }
            inputContext.settle(st, resolved, accepted);
            if (!accepted) {
                String code = change.decision() == TurnAdmission.Decision.BUSY ? "BUSY" : "DUPLICATE_TURN";
                downlink.sendTextError(session, st.ctx, code, "text candidate rejected",
                        request.segmentId(), request.requestId());
                return;
            }
            if (!st.conversationScoped && !st.navigation.proposals() && !st.turnContext) st.ctx = context;
            apply(st, change);
            schedule(() -> acceptedTextRequests.remove(key, token));
        } finally {
            if (!accepted) acceptedTextRequests.remove(key, token);
        }
    }

    void onTurnCommit(GatewayConnection st, Map<String, Object> payload) {
        var ref = st.turns.lookup(new TurnAdmission.Identity(st.epoch, stringValue(payload.get("utteranceId")),
                stringValue(payload.get("segmentId")), null));
        if (ref != null) confirm(st, ref, TurnAdmission.Evidence.TURN_COMMIT);
    }

    private void confirm(GatewayConnection st, TurnRef ref, TurnAdmission.Evidence evidence) {
        if (st.closed || !connections.isCurrent(st)) return;
        TurnAdmission.Transition<Pending> change;
        synchronized (st.turns) {
            var owner = st.owners.get(ref);
            if (owner == null || owner.completion().expired()) return;
            change = st.turns.confirm(ref, evidence);
        }
        apply(st, change);
    }

    void onCancelTurn(GatewayConnection st, Map<String, Object> payload) {
        String segment = stringValue(payload.get("segmentId"));
        if (segment == null || segment.isBlank()) return;
        TurnRef target = null;
        for (var ref : st.owners.keySet()) {
            if (!segment.equals(ref.segmentId())) continue;
            if (target != null) return; // ambiguous legacy cancel
            target = ref;
        }
        if (target != null) cancel(st, target);
    }

    private void cancel(GatewayConnection st, TurnRef ref) {
        var change = st.turns.finish(ref, TurnAdmission.Outcome.CANCELLED);
        if (change.ref() == null) {
            // Finished replies may still own a document stream.
            var owner = st.owners.get(ref);
            if (owner != null && owner.permit().revoke(TurnOutputPermit.RevocationReason.CANCELLED)) {
                st.travelReady.remove(ref.utteranceId(), owner.permit());
                st.cancelProvider(owner);
            }
            return;
        }
        OnlineSpeechStream stream = null;
        if (ref == st.capture) {
            stream = st.onlineStream;
            clearCapture(st);
        }
        apply(st, change);
        finishStream(stream);
        for (var slot : change.released()) {
            if (slot.work() != null && slot.work().started.compareAndSet(false, true)) finishStream(slot.work().segment.inputStream());
        }
    }

    private static void finishStream(OnlineSpeechStream stream) {
        try { if (stream != null) stream.finish(); }
        catch (RuntimeException ignored) { /* Already revoked. */ }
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
        if (event.event() == com.autovoice.server.contracts.DialogueEvent.Type.CLOSE) {
            var snapshot = st.turns.snapshot();
            for (var ref : new TurnRef[]{snapshot.queued(), snapshot.recording(), snapshot.processing()}) {
                var owner = ref == null ? null : st.owners.get(ref);
                if (owner != null && matchesBusinessTask(owner.context(), event)) cancel(st, ref);
            }
        }
        long order = st.turns.snapshot().highWater();
        synchronized(st.dialogueGate) {
            if(st.closed)return;
            dialogueEndpoint.request(st.session,context,event,st.dialoguePending,st.dialogueGate,
                    ()->connections.isCurrent(st) && !st.closed && st.dialogueNegotiated && st.session.isOpen()
                            && (!st.conversationScoped || st.activeConversation == context)
                            && (event.event() == com.autovoice.server.contracts.DialogueEvent.Type.CLOSE
                                || st.turns.snapshot().highWater() == order));
        }
    }

    private static boolean matchesBusinessTask(SessionContext context, com.autovoice.server.contracts.DialogueEvent event) {
        return context!=null && context.sessionId().equals(event.sessionId()) && context.attrs().get(BusinessDialogue.ATTR_CONTEXT)
                instanceof com.autovoice.server.contracts.BusinessContext input
                && input.businessTaskId().equals(event.businessTaskId()) && input.businessRevision()==event.baseRevision();
    }

    static final class Pending {
        SegmentWork segment;
        final AtomicBoolean started = new AtomicBoolean();
    }

    // Install before publishing the work to a concurrent promotion. The alarm also covers
    // a blocked synchronous provider or an executor that has not started this work yet.
    private void arm(GatewayConnection st, Pending pending) {
        var work = pending.segment;
        try {
            var alarm = scheduler.schedule(() -> expire(st, pending),
                    work.deadline().remainingNanos(), TimeUnit.NANOSECONDS);
            work.completion().arm(work.deadline(), alarm);
        } catch (RejectedExecutionException shutdown) {
            // Handler destruction closes admission before shutting down this scheduler.
            if (!st.closed) throw shutdown;
        }
    }

    private void expire(GatewayConnection st, Pending pending) {
        var work = pending.segment;
        TurnAdmission.Transition<Pending> change;
        Runnable deliver;
        synchronized (st.turns) {
            change = st.turns.finish(work.ref(), TurnAdmission.Outcome.COMPLETE);
            if (change.ref() == null) return;
            deliver = work.completion().timeout();
            // Stop waiting without cancelling arbitration candidates.
            work.outputPermit().markRevoked(TurnOutputPermit.RevocationReason.CANCELLED);
        }
        work.outputPermit().wake();
        apply(st, change);
        deliver.run();
        if (pending.started.compareAndSet(false, true)) finishStream(work.inputStream());
    }

    private void apply(GatewayConnection st, TurnAdmission.Transition<Pending> change) {
        change.wake();
        for (var action : change.actions()) {
            var owner = st.owners.get(action.ref());
            if (owner != null) owner.completion().discard(); // exact revocation reason wins
        }
        st.revoke(change);
        for (var slot : change.released()) {
            if (slot.work() != null) slot.work().segment.completion().stopTimer();
            schedulePermitCleanup(st, slot.ref());
        }
        var pending = change.start();
        if (pending == null) return;
        var work = pending.segment;
        try {
            // Admission owns the work until finish. A stalled executor must not retain
            // expired snapshots (especially PCM) behind a blocked synchronous provider.
            var queued = new java.lang.ref.WeakReference<>(pending);
            st.connExecutor.execute(() -> {
                var next = queued.get();
                if (next != null && next.started.compareAndSet(false, true)) processSegment(st, next.segment);
            });
        } catch (RejectedExecutionException rejected) {
            work.completion().error(() -> {
                if (work.textRequest() == null) downlink.sendError(st.session, work.ctx(), "BUSY", "worker unavailable", work.segmentId());
                else downlink.sendTextError(st.session, work.ctx(), "BUSY", "worker unavailable", work.segmentId(), work.ref().requestId());
            });
            apply(st, st.turns.finish(work.ref(), TurnAdmission.Outcome.CANCELLED));
            if (pending.started.compareAndSet(false, true)) GatewayConnection.cancelStream(work.inputStream());
        }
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
            if (!work.completion().begin()) {
                finishStream(inputStream);
                return;
            }
            inFlightTurns.incrementAndGet(); // D12a:在途轮次计数(排空判定)
            inFlightStarted = true;
            TurnKey turnKey = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), utteranceId);
            Long completedUntil = completedTurns.get(turnKey);
            if (completedUntil != null && completedUntil > System.nanoTime()) {
                GatewayConnection.cancelStream(inputStream);
                if (work.outputPermit().allowsOutput()) {
                    if (work.textRequest() != null) {
                        work.completion().error(() -> downlink.sendTextError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed",
                                segmentId, work.textRequest().requestId()));
                    } else {
                        work.completion().error(() -> downlink.sendError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed", segmentId));
                    }
                }
                return;
            }
            if (completedUntil != null) completedTurns.remove(turnKey, completedUntil);
            var processing = st.processing.apply(work);
            SegmentPipeline.SegmentResult result;
            try {
                if (work.textRequest() != null) {
                    result = textEndpoint.process(work.textRequest(), ctx,
                            work.outputPermit().revoked(),
                            streams.streamSink(session, st, ctx, work.ref(), work.outputPermit()), nlu, processing.arbiter(), work.deadline());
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
                    if (onlineCandidate == null && work.deadline().remainingNanos() == 0) return;
                    result = processing.pipeline().handleSegment(pcm, ctx, utteranceId, segmentId,
                            streams.streamSink(session, st, ctx, work.ref(), work.outputPermit()),
                            asrSink(st, ctx, work.ref(),
                                    work.outputPermit(), work.asrTrace()),
                            onlineCandidate, work.outputPermit().revoked(), work.asrTrace().transcript);
                }
            } catch (RuntimeException e) {
                if (work.textRequest() != null) {
                    LOG.warn("text request failed: segment={}", segmentId, e);
                    if (work.outputPermit().allowsOutput()) {
                        work.completion().error(() -> downlink.sendTextError(session, ctx, "TEXT_PROCESS_FAILED",
                                "text request failed", segmentId, work.textRequest().requestId()));
                    }
                    return;
                }
                // 防御：pipeline 保证不抛异常；意外失败仍走兜底话术
                result = SegmentPipeline.timeoutReply();
            }
            if (work.deadline().remainingNanos() == 0) return;
            if (result != null && work.textRequest() == null && result.asrText() != null && !result.asrText().isBlank()) {
                confirm(st, work.ref(), TurnAdmission.Evidence.FINAL_ASR);
            }
            if (result == null || !work.outputPermit().allowsOutput()) {
                // 会话层已撤销输出：不缓存、不下发决策、不回复；候选仍自然完成。
                return;
            }
            if (!result.traditionalNlu() && result.audio() == null && !result.streamed() && blockedResult(result, ctx)) {
                st.cancelProvider(st.owners.get(work.ref()));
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
            if (!work.outputPermit().allowsOutput() || st.closed) return;
            long completedUntilNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TURN_CACHE_TTL_MS);
            completedTurns.put(turnKey, completedUntilNs);
            schedule(() -> completedTurns.remove(turnKey, completedUntilNs));
            for (DecisionEntry entry : processing.decisions()) {
                if (!work.outputPermit().allowsOutput() || st.closed) return;
                downlink.send(session, "decision", MAPPER.convertValue(entry,
                        new TypeReference<Map<String, Object>>() {}));
            }
            if (result.navigation() != null) {
                var proposal = result.navigation();
                work.outputPermit().admit(() -> {
                    if (!connections.isCurrent(st) || st.closed) return;
                    if (!st.navigation.proposals()) {
                        work.completion().error(() -> downlink.sendError(session,ctx,"UNSUPPORTED_CAPABILITY","proposal not negotiated",segmentId));
                        return;
                    }
                    work.completion().result(() -> downlink.sendNavigation(session,ctx,proposal,segmentId,
                            work.textRequest() == null ? null : work.textRequest().requestId(),inputStream != null));
                });
                return;
            }
            if (!result.streamed() && work.outputPermit().allowsOutput()) {
                if (result.dialogue() != null) {
                    var admittedResult = result;
                    synchronized (st.dialogueGate) {
                        work.outputPermit().admit(() -> {
                            if (connections.isCurrent(st) && work.completion().active() && st.dialogueNegotiated
                                    && businessDialogue.stage(ctx, admittedResult.dialogue())
                                    && !st.closed && work.outputPermit().allowsOutput()) {
                                work.completion().result(() -> downlink.sendReply(session, admittedResult, segmentId,
                                        work.textRequest() == null ? null : work.textRequest().requestId(), ctx));
                            }
                        });
                    }
                    return;
                }
                var reply = result;
                work.outputPermit().admit(() -> {
                    if (!connections.isCurrent(st) || st.closed) return;
                    if (!work.completion().active()) return;
                    var delivery = streams.prepareDelivery(st, ctx, utteranceId, segmentId, reply, work.outputPermit());
                    if (work.outputPermit().allowsOutput())
                        work.completion().result(() -> downlink.sendReply(session, delivery, segmentId, work.ref().requestId(), ctx));
                });
            }
        } finally {
            if (inFlightStarted) {
                inFlightTurns.updateAndGet(current -> Math.max(0, current - 1));
            }
            work.completion().discard();
            apply(st, st.turns.finish(work.ref(), TurnAdmission.Outcome.COMPLETE));
        }
    }

    private void schedule(Runnable cleanup) {
        try { scheduler.schedule(cleanup, TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS); }
        catch (RejectedExecutionException stopped) { LOG.debug("gateway scheduler stopped", stopped); }
    }

    private void schedulePermitCleanup(GatewayConnection st, TurnRef ref) {
        var weak = new java.lang.ref.WeakReference<>(st);
        schedule(() -> {
            var connection = weak.get();
            if (connection == null) return;
            var change = connection.turns.cleanup(ref);
            if (change.ref() != ref) return;
            change.wake();
            connection.travelReady.remove(ref.utteranceId(), change.permit());
            var owner = connection.owners.remove(ref);
            if (owner != null) owner.release().getAsBoolean();
        });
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
                                  TurnRef ref, TurnOutputPermit outputPermit, AsrTurnTrace asrTrace) {
        String segmentId = ref.segmentId();
        return new OnlineAsrSink() {
            private final AtomicBoolean turnEstablishedSent = new AtomicBoolean();

            private boolean active() {
                var state = st.turns.snapshot();
                return !st.closed && connections.isCurrent(st) && outputPermit.allowsOutput()
                        && (ref == state.recording() || ref == state.processing() || ref == state.queued());
            }

            @Override public void onTurnEstablished() {
                if (segmentId == null || !active() || !turnEstablishedSent.compareAndSet(false, true)) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                GatewayDownlink.putConversation(payload, context);
                downlink.send(st.session, "asr_turn_started", payload);
            }

            @Override public void onResult(String text, boolean isFinal) {
                if (!active() || text == null || isFinal && text.isBlank()) return;
                if (isFinal) {
                    confirm(st, ref, TurnAdmission.Evidence.FINAL_ASR);
                    asrTrace.transcript.complete(text);
                }
                if (ContentSafety.blockedInput(text, context)) return;
                asrTrace.onResult(text, isFinal);
                if (segmentId == null || !active()) return;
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

    record SegmentWork(TurnRef ref, byte[] pcm, SessionContext ctx, String utteranceId, String segmentId,
                       OnlineSpeechStream inputStream, TurnOutputPermit outputPermit,
                       AsrTurnTrace asrTrace, GatewayTextEndpoint.TextRequest textRequest,
                       TurnCompletion completion, TurnDeadline deadline) {}
}
