package com.autovoice.server.gateway;

import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.OperationSink;
import com.autovoice.server.contracts.OnlineSpeechProvider;
import com.autovoice.server.contracts.OnlineSpeechResult;
import com.autovoice.server.contracts.OnlineSpeechStream;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.RequestLocation;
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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final long drainTimeoutMs;

    /** Short-lived duplicate marker. Duplicate turns are rejected; business replies are never replayed. */
    private final ConcurrentMap<TurnKey, Long> completedTurns = new ConcurrentHashMap<>();
    /** Accepted explicit text IDs are never replayed, including after reconnect. */
    private final ConcurrentMap<TurnKey, Long> acceptedTextRequests = new ConcurrentHashMap<>();

    private GatewayConnection.Owner claim(GatewayConnection st, TurnRef ref, SessionContext context,
                                          TurnOutputPermit permit, boolean legacy) {
        return new GatewayConnection.Owner(context, permit, new TurnCompletion(st, ref, permit, downlink, legacy),
                new GatewayConnection.Operations(st));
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
        downlink.drain.begin(scheduler, drainTimeoutMs, connections::closeAll);
    }

    boolean drainComplete() {
        return downlink.drain.safe();
    }

    boolean isDraining() {
        return draining || downlink.drain.draining();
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
        GatewayConnection.Capture input;
        OnlineSpeechStream stream;
        boolean overflow;
        synchronized (st.turns) {
            input = st.capture;
            if (input == null || input.sealed || !input.owner.permit().allowsOutput()) return;
            overflow = (long) input.pcm.size() + bytes.length > maxAudioBytes;
            stream = input.stream;
        }
        if (!overflow) {
            if (!st.chargeAudio(bytes.length)) return;
            synchronized (st.turns) {
                if (st.closed || st.capture != input || input.sealed || !input.owner.permit().allowsOutput()) return;
                input.pcm.writeBytes(bytes);
            }
        }
        if (overflow) {
            input.owner.completion().reject(out -> out.sendError(st.session, input.owner.context(),
                    "AUDIO_TOO_LARGE", "audio segment exceeds " + maxAudioBytes + " bytes", input.ref.segmentId()));
            abortCapture(st, input);
        } else if (stream != null) {
            try { stream.append(bytes); }
            catch (RuntimeException error) {
                synchronized (st.turns) {
                    if (st.capture != input || input.stream != stream) return;
                    input.stream = null;
                }
                GatewayConnection.cancelStream(stream);
                LOG.warn("streaming ASR append failed; batch fallback on audio_end", error);
            }
        }
    }

    // Admission can retire before the writer claims the result. Owners survive both phases.
    private static boolean inFlight(GatewayConnection st, String id, String segment, String request) {
        if (id == null || segment == null || segment.isBlank()) return false;
        synchronized (st.turns) {
            for (var entry : st.owners.entrySet()) {
                var ref = entry.getKey();
                if (ref.epoch() == st.epoch && id.equals(ref.utteranceId()) && segment.equals(ref.segmentId())
                        && Objects.equals(request, ref.requestId()))
                    return entry.getValue().completion().awaitingCommit();
            }
            return false;
        }
    }

    void sealCapture(GatewayConnection st) {
        synchronized (st.turns) {
            if (st.capture != null) st.capture.sealed = true;
        }
    }

    /** audio_start：未握手不处理；开始累积，记录 utteranceId（优先采纳端侧值，缺失回退自增）与可选 segmentId。 */
    void onAudioStart(GatewayConnection st, Map<String, Object> payload) {
        if (st.ctx == null) {
            return; // 未收到合法 hello 前不处理后续音频
        }
        // Binary frames have no identity. Even an invalid start ends the known PCM
        // boundary. Keep the previous bytes for audio_end, resume only on admission.
        String segment = stringValue(payload.get("segmentId"));
        String id = stringValue(payload.get("utteranceId"));
        boolean validSession = st.ctx.sessionId().equals(payload.get("sessionId"));
        boolean validFormat = Integer.valueOf(16000).equals(payload.get("sampleRate"))
                && Integer.valueOf(1).equals(payload.get("channels"))
                && "pcm_s16le".equals(payload.get("encoding"));
        synchronized (st.turns) {
            boolean retry = validSession && validFormat && inFlight(st, id, segment, null);
            if (retry && st.capture != null && id.equals(st.capture.ref.utteranceId())
                    && segment.equals(st.capture.ref.segmentId())) return;
            sealCapture(st);
            if (retry || isDraining()) return;
        }
        if (!validSession) {
            downlink.rejectInput(st, st.ctx, "BAD_SESSION", "session mismatch", segment, null, false);
            return;
        }
        if (!validFormat) {
            downlink.rejectInput(st, st.ctx, "INVALID_REQUEST", "unsupported audio format", segment, null, false);
            return;
        }
        if (payload.containsKey("segmentId") && (segment == null || segment.isBlank())
                || payload.containsKey("utteranceId") && (id == null || id.isBlank())) {
            downlink.rejectInput(st, st.ctx, "INVALID_REQUEST", "invalid audio identity", segment, null, false);
            return;
        }
        boolean legacy = id == null;
        if (legacy) id = "u-" + ++st.segmentSeq;
        if (completed(st, id)) {
            downlink.rejectInput(st, st.ctx, "DUPLICATE_TURN", "turn already completed", segment, null, false);
            return;
        }
        var resolved = inputContext.prepare(st, payload, false);
        if (resolved == null) return;
        if (st.ownsCorrelation(segment, null)) {
            inputContext.settle(st, resolved, false);
            downlink.sendError(st.session, st.ctx, "DUPLICATE_TURN", "audio segment in use", null);
            return;
        }
        SessionContext context = resolved.context();
        var identity = new TurnAdmission.Identity(st.epoch, id, segment, null);
        context = RequestLocation.replace(context, payload, System.currentTimeMillis());
        TurnAdmission.Transition<Pending> registration;
        GatewayConnection.Capture input = null;
        GatewayConnection.Capture previous = null;
        String providerId = online.id();
        synchronized (st.turns) {
            registration = st.turns.replaceCapture(identity);
            if (registration.ref() != null) {
                st.realtimeChat.admitted(registration.ref());
                context = streams.attachNews(st, context, registration.permit());
                var owner = claim(st, registration.ref(), context, registration.permit(), legacy);
                st.owners.put(registration.ref(), owner);
                previous = st.capture;
                var trace = new AsrTurnTrace(st.scopeRecorder(recorder), id, providerId,
                        com.autovoice.server.contracts.NavigationTurns.protects(context));
                input = new GatewayConnection.Capture(registration.ref(), owner, trace, legacy);
                st.capture = input;
                st.anonymous = null;
                st.segmentId = segment;
                if (!st.conversationScoped && !st.navigation.proposals() && !st.turnContext) st.ctx = context;
            }
        }
        if (previous != null) {
            GatewayConnection.cancelStream(previous.stream);
            apply(st, registration);
        }
        inputContext.settle(st, resolved, input != null);
        if (input == null) {
            String code = registration.decision() == TurnAdmission.Decision.BUSY ? "BUSY" : "DUPLICATE_TURN";
            downlink.rejectInput(st, st.ctx, code, "audio candidate rejected", segment, null, false);
            return;
        }
        if (!input.owner.completion().active()) return;
        if (st.lease != null) {
            var pending = new java.lang.ref.WeakReference<>(input);
            var connection = new java.lang.ref.WeakReference<>(st);
            scheduler.schedule(() -> Thread.startVirtualThread(() -> {
                var current = connection.get();
                var capture = pending.get();
                if (current == null || capture == null) return;
                synchronized (current.turns) {
                    if (current.capture != capture) return;
                }
                abortCapture(current, capture);
            }), 60, TimeUnit.SECONDS);
        }
        LOG.info("audio_start_received recordId={} hasLocationContext={} hasCoordinates={} usableFix={}",
                id, payload.containsKey("locationContext"),
                payload.containsKey("latitude") && payload.containsKey("longitude"),
                RequestLocation.nearbyLocation(context) != null);
        try {
            // The streaming provider may prepare a travel task before arbitration finishes.
            // Keep its document outlet, but never release answer audio/text before the gate.
            OnlineAudioSink documentSink = streams.streamSink(st.session, st, context, input.ref, input.owner.permit());
            var stages = input.owner.operations();
            var opened = online.openStream(context, id,
                    new OperationSink.StageSource() {
                        @Override public OperationSink.Authority stages() { return stages; }
                        @Override public void onDocument(String operation, String text) {
                            documentSink.onDocument(operation, text);
                        }
                    },
                    asrSink(st, context, input.ref, input.owner.permit(), input.trace));
            if (opened == null) {
                input.trace.useBatch("streaming_unsupported", null);
                return;
            }
            synchronized (st.turns) {
                if (!st.closed && st.capture == input && input.owner.permit().allowsOutput()
                        && input.pcm.size() == 0) {
                    input.stream = opened;
                    return;
                }
            }
            GatewayConnection.cancelStream(opened);
        } catch (RuntimeException error) {
            input.trace.useBatch("streaming_start_failed", error);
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
        if (st.ctx == null) return;
        if (!st.ctx.sessionId().equals(payload.get("sessionId"))) {
            downlink.sendError(st.session, st.ctx, "BAD_SESSION", "session mismatch", null);
            return;
        }
        GatewayConnection.Capture input;
        GatewayConnection.AnonymousSnapshot snapshot;
        TurnAdmission.Transition<Pending> change = null;
        synchronized (st.turns) {
            input = st.capture;
            snapshot = st.anonymous;
            if (input == null && snapshot == null) return;
            var ref = input == null ? snapshot.ref() : input.ref;
            if (payload.containsKey("segmentId") && !Objects.equals(payload.get("segmentId"), ref.segmentId())
                    || payload.containsKey("utteranceId") && !ref.utteranceId().equals(payload.get("utteranceId"))) return;
            if (input == null) {
                st.anonymous = null;
            } else if (input.pcm.size() != 0) {
                input.trace.markFinish();
                var pending = new Pending();
                var deadline = TurnDeadline.start(st.safetyTimeoutMs, false, System::nanoTime);
                pending.segment = new SegmentWork(ref, input.pcm.toByteArray(), input.owner.context(),
                        ref.utteranceId(), ref.segmentId(), input.stream, input.owner.permit(), input.trace,
                        null, input.owner.completion(), deadline);
                st.capture = null;
                change = st.turns.offerAndConfirm(ref, pending, TurnAdmission.Evidence.NONE);
                if (change.ref() != null) arm(st, pending);
            }
        }
        if (input == null) {
            if (!st.closed && snapshot.location() != null) {
                online.observeAnonymousLocation(snapshot.location());
            }
        } else if (change == null) {
            abortCapture(st, input);
        } else if (change.ref() == null) {
            GatewayConnection.cancelStream(input.stream);
        } else {
            apply(st, change);
        }
    }

    private void abortCapture(GatewayConnection st, GatewayConnection.Capture input) {
        input.owner.completion().discard();
        TurnAdmission.Transition<Pending> change;
        synchronized (st.turns) {
            if (st.capture != input) return;
            st.capture = null;
            change = st.turns.finish(input.ref, TurnAdmission.Outcome.CANCELLED);
        }
        apply(st, change);
        GatewayConnection.cancelStream(input.stream);
    }

    private boolean completed(GatewayConnection st, String id) {
        var key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), id);
        Long until = completedTurns.get(key);
        return until != null && until > System.nanoTime();
    }

    /** 显式文本提交：独立于 audio/ASR，但共享本连接的轮次槽与输出许可。 */
    void onTextRequest(GatewayConnection st, Map<String, Object> payload) {
        GatewayTextEndpoint.TextRequest request;
        try {
            request = textEndpoint.validate(payload, st.ctx);
        } catch (GatewayTextEndpoint.InvalidTextRequest error) {
            String requestId = stringValue(payload.get("requestId"));
            downlink.rejectInput(st, st.ctx, error.code(), error.getMessage(),
                    stringValue(payload.get("segmentId")),
                    requestId != null && requestId.length() <= 128 ? requestId : null, true);
            return;
        }
        if (inFlight(st, request.utteranceId(), request.segmentId(), request.requestId())) return;
        var key = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), request.requestId());
        long token = System.nanoTime();
        if (acceptedTextRequests.putIfAbsent(key, token) != null) {
            downlink.rejectInput(st, st.ctx, "DUPLICATE_REQUEST", "request already accepted",
                    request.segmentId(), request.requestId(), true);
            return;
        }
        boolean accepted = false;
        try {
            if (completed(st, request.utteranceId())) {
                downlink.rejectInput(st, st.ctx, "DUPLICATE_TURN", "turn already completed",
                        request.segmentId(), request.requestId(), true);
                return;
            }
            var resolved = inputContext.prepare(st, payload, true);
            if (resolved == null) return;
            SessionContext context = resolved.context();
            context = RequestLocation.replace(context, payload, System.currentTimeMillis());
            var identity = new TurnAdmission.Identity(st.epoch, request.utteranceId(), request.segmentId(), request.requestId());
            var pending = new Pending();
            TurnAdmission.Transition<Pending> change;
            GatewayConnection.Capture displaced = null;
            // Publish the exact work before a concurrent finish can promote this slot.
            synchronized (st.turns) {
                var deadline = TurnDeadline.start(st.safetyTimeoutMs, true, System::nanoTime);
                change = st.turns.offerText(identity, pending);
                accepted = change.ref() != null;
                if (accepted) {
                    st.realtimeChat.admitted(change.ref());
                    if (!change.released().isEmpty()) {
                        displaced = st.capture;
                        st.capture = null;
                        if (displaced != null && displaced.anonymous && displaced.stream == null
                                && displaced.pcm.size() > 0) {
                            st.anonymous = new GatewayConnection.AnonymousSnapshot(displaced.ref,
                                    RequestLocation.from(displaced.owner.context()));
                        }
                    }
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
            if (displaced != null) GatewayConnection.cancelStream(displaced.stream);
            inputContext.settle(st, resolved, accepted);
            if (!accepted) {
                String code = change.decision() == TurnAdmission.Decision.BUSY ? "BUSY" : "DUPLICATE_TURN";
                downlink.rejectInput(st, st.ctx, code, "text candidate rejected",
                        request.segmentId(), request.requestId(), true);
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
        st.realtimeChat.cancel(segment);
        TurnRef target = null;
        for (var ref : st.owners.keySet()) {
            if (!segment.equals(ref.segmentId())) continue;
            if (target != null) return; // ambiguous legacy cancel
            target = ref;
        }
        if (target != null) cancel(st, target);
    }

    private void cancel(GatewayConnection st, TurnRef ref) {
        OnlineSpeechStream stream = null;
        TurnAdmission.Transition<Pending> change;
        synchronized (st.turns) {
            change = st.turns.finish(ref, TurnAdmission.Outcome.CANCELLED);
            if (st.capture != null && st.capture.ref == ref) {
                stream = st.capture.stream;
                st.capture = null;
            }
            if (st.anonymous != null && st.anonymous.ref() == ref) st.anonymous = null;
        }
        if (change.ref() == null) {
            // Finished replies may still own a document stream.
            var owner = st.owners.get(ref);
            if (owner != null && owner.permit().revoke(TurnOutputPermit.RevocationReason.CANCELLED)) {
                st.travelReady.remove(ref.utteranceId(), owner.permit());
                st.cancelProvider(owner);
            }
            return;
        }
        apply(st, change);
        GatewayConnection.cancelStream(stream);
        for (var slot : change.released()) {
            if (slot.work() != null) slot.work().cancelUnstarted();
        }
    }

    /** 业务对话事件：首次关闭获准后才撤销原任务的轮次。 */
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
        // Freeze original operations before dispatch. A late decision must never target a replacement.
        var targets = new java.util.ArrayList<TurnRef>(3);
        long order;
        synchronized (st.turns) {
            var snapshot = st.turns.snapshot();
            order = snapshot.highWater();
            if (event.event() == com.autovoice.server.contracts.DialogueEvent.Type.CLOSE) {
                for (var ref : new TurnRef[]{snapshot.queued(), snapshot.recording(), snapshot.processing()}) {
                    var owner = ref == null ? null : st.owners.get(ref);
                    if (owner != null && matchesBusinessTask(owner.context(), context, event)) targets.add(ref);
                }
            }
        }
        synchronized(st.dialogueGate) {
            if(st.closed)return;
            dialogueEndpoint.request(st.session,context,event,st.dialoguePending,st.dialogueGate,
                    () -> dialogueCurrent(st, context),
                    () -> st.turns.snapshot().highWater() == order,
                    () -> targets.forEach(ref -> cancel(st, ref)), () -> st.lease == null || st.lease.revalidate());
        }
    }

    private boolean dialogueCurrent(GatewayConnection st, SessionContext context) {
        if (!connections.isCurrent(st) || st.closed || !st.dialogueNegotiated || !st.session.isOpen()) return false;
        if (st.conversationScoped) return st.activeConversation == context;
        // Text and speech may refresh request attributes within the same binding.
        var bound = st.ctx;
        return bound != null && context.sessionId().equals(bound.sessionId())
                && Objects.equals(context.attrs().get(BusinessDialogue.ATTR_CONNECTION),
                                  bound.attrs().get(BusinessDialogue.ATTR_CONNECTION));
    }

    private static boolean matchesBusinessTask(SessionContext context, SessionContext bound,
                                               com.autovoice.server.contracts.DialogueEvent event) {
        return context!=null && context.sessionId().equals(event.sessionId()) && context.attrs().get(BusinessDialogue.ATTR_CONTEXT)
                instanceof com.autovoice.server.contracts.BusinessContext input
                && input.businessTaskId().equals(event.businessTaskId()) && Objects.equals(
                        context.attrs().get(BusinessDialogue.ATTR_CONNECTION),
                        bound.attrs().get(BusinessDialogue.ATTR_CONNECTION));
    }

    static final class Pending {
        SegmentWork segment;
        final AtomicBoolean started = new AtomicBoolean();

        void cancelUnstarted() {
            if (started.compareAndSet(false, true)) GatewayConnection.cancelStream(segment.inputStream());
        }
    }

    // Install before publishing the work to a concurrent promotion. The alarm also covers
    // a blocked synchronous provider or an executor that has not started this work yet.
    private void arm(GatewayConnection st, Pending pending) {
        var work = pending.segment;
        var owner = st.owners.get(work.ref());
        if (owner != null) owner.operations().bindDeadline(work.deadline());
        try {
            var alarm = scheduler.schedule(() -> Thread.startVirtualThread(() -> downlink.drain.runPending(() -> expire(st, pending))),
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
            // Stop waiting without cancelling arbitration candidates. The bound deadline
            // independently prevents new model/tool stages even if this alarm runs late.
            work.outputPermit().markRevoked(TurnOutputPermit.RevocationReason.CANCELLED);
        }
        work.outputPermit().wake();
        apply(st, change);
        deliver.run();
        pending.cancelUnstarted();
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
                if (next != null) downlink.drain.runPending(() -> {
                    if (next.started.compareAndSet(false, true)) processSegment(st, next.segment);
                });
            });
        } catch (RejectedExecutionException rejected) {
            work.completion().reject(out -> {
                if (work.textRequest() == null) out.sendError(st.session, work.ctx(), "BUSY", "worker unavailable", work.segmentId());
                else out.sendTextError(st.session, work.ctx(), "BUSY", "worker unavailable", work.segmentId(), work.ref().requestId());
            });
            apply(st, st.turns.finish(work.ref(), TurnAdmission.Outcome.CANCELLED));
            pending.cancelUnstarted();
        }
    }

    /**
     * 工作线程执行段处理：只读快照（不回写当前采集），
     * Dispatch through the connection writer.
     * 已全部入队（arbiter 胜方恒先 sink.log 后 complete，迟到者被 CAS 拒绝），drain 无竞态。
     */
    private void processSegment(GatewayConnection st, SegmentWork work) {
        WebSocketSession session = st.session;
        byte[] pcm = work.pcm();
        SessionContext ctx = work.ctx();
        String utteranceId = work.utteranceId();
        String segmentId = work.segmentId();
        OnlineSpeechStream inputStream = work.inputStream();
        try {
            if (!work.completion().begin()) {
                GatewayConnection.cancelStream(inputStream);
                return;
            }
            TurnKey turnKey = new TurnKey(st.deviceId != null ? st.deviceId : st.ctx.sessionId(), utteranceId);
            Long completedUntil = completedTurns.get(turnKey);
            if (completedUntil != null && completedUntil > System.nanoTime()) {
                GatewayConnection.cancelStream(inputStream);
                if (work.outputPermit().allowsOutput()) {
                    if (work.textRequest() != null) {
                        work.completion().error(out -> out.sendTextError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed",
                                segmentId, work.textRequest().requestId()));
                    } else {
                        work.completion().error(out -> out.sendError(session, ctx, "DUPLICATE_TURN",
                                "this turn has already completed and will not be replayed", segmentId));
                    }
                }
                return;
            }
            if (completedUntil != null) completedTurns.remove(turnKey, completedUntil);
            var processing = st.processing.apply(work);
            if (!work.completion().active()) {
                GatewayConnection.cancelStream(inputStream);
                return;
            }
            SegmentPipeline.SegmentResult result;
            try {
                if (work.textRequest() != null) {
                    if (st.lease != null && !st.lease.revalidate()) return;
                    result = textEndpoint.process(work.textRequest(), ctx,
                            work.outputPermit().revoked(),
                            streams.streamSink(session, st, ctx, work.ref(), work.outputPermit()), nlu, processing.arbiter(), work.deadline());
                } else {
                    if (st.lease != null && !st.lease.revalidate()) {
                        GatewayConnection.cancelStream(inputStream);
                        return;
                    }
                    var output = streams.streamSink(session, st, ctx, work.ref(), work.outputPermit());
                    CompletableFuture<OnlineSpeechResult> onlineCandidate = null;
                    if (inputStream != null) {
                        try {
                            CompletableFuture<OnlineSpeechResult> streamed = inputStream instanceof OperationSink.Stream owned
                                    ? owned.finish(OperationSink.documents(output)) : inputStream.finish();
                            var trace = work.asrTrace();
                            streamed.whenComplete((value, error) -> {
                                if (error != null) trace.onFailure(error);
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
                            output,
                            asrSink(st, ctx, work.ref(),
                                    work.outputPermit(), work.asrTrace()),
                            onlineCandidate, work.outputPermit().revoked(), work.asrTrace().transcript);
                }
            } catch (RuntimeException e) {
                if (work.textRequest() != null) {
                    LOG.warn("text request failed: segment={}", segmentId, e);
                    if (work.outputPermit().allowsOutput()) {
                        work.completion().error(out -> out.sendTextError(session, ctx, "TEXT_PROCESS_FAILED",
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
            if (RealtimeChatBridge.entry(result) && st.realtimeChat.standalone()
                    && (!st.realtimeChat.negotiated() || work.textRequest() != null)) {
                String hint = st.realtimeChat.negotiated() ? "请使用语音进入闲聊模式。" : "请升级客户端后使用闲聊模式。";
                result = new SegmentPipeline.SegmentResult(hint, hint, null, result.asrText());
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
                downlink.guarded(st.writer, work.ref(), work.outputPermit()::allowsOutput).send(session, "decision", MAPPER.convertValue(entry,
                        new TypeReference<Map<String, Object>>() {}));
            }
            if (result.navigation() != null) {
                var proposal = result.navigation();
                work.outputPermit().admit(() -> {
                    if (!connections.isCurrent(st) || st.closed) return;
                    if (!st.navigation.proposals()) {
                        work.completion().error(out -> out.sendError(session,ctx,"UNSUPPORTED_CAPABILITY","proposal not negotiated",segmentId));
                        return;
                    }
                    work.completion().result(out -> out.sendNavigation(session,ctx,proposal,segmentId,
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
                                work.completion().result(out -> out.sendReply(session, admittedResult, segmentId,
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
                        work.completion().result(out -> out.sendReply(session, delivery, segmentId, work.ref().requestId(), ctx),
                                work.textRequest() == null && RealtimeChatBridge.entry(delivery));
                });
            }
        } finally {
            work.completion().discard();
            apply(st, st.turns.finish(work.ref(), TurnAdmission.Outcome.COMPLETE));
        }
    }

    private void schedule(Runnable cleanup) {
        try { scheduler.schedule(() -> Thread.startVirtualThread(cleanup), TURN_CACHE_TTL_MS, TimeUnit.MILLISECONDS); }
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

            // Normal retirement frees the slot without revoking accepted output.
            private boolean deliverable() {
                return !st.closed && connections.isCurrent(st) && outputPermit.allowsOutput();
            }

            private boolean active() {
                var state = st.turns.snapshot();
                return deliverable()
                        && (ref == state.recording() || ref == state.processing() || ref == state.queued());
            }

            @Override public void onTurnEstablished() {
                if (segmentId == null || !active() || !turnEstablishedSent.compareAndSet(false, true)) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                GatewayDownlink.putConversation(payload, context);
                downlink.guarded(st.writer, ref, this::deliverable).send(st.session, "asr_turn_started", payload);
            }

            @Override public void onResult(String text, boolean isFinal) {
                if (!active() || text == null || isFinal && text.isBlank()) return;
                if (isFinal && !asrTrace.transcript.claimFinal()) return;
                boolean visible;
                try {
                    if (isFinal) confirm(st, ref, TurnAdmission.Evidence.FINAL_ASR);
                    visible = !ContentSafety.blockedInput(text, context);
                    if (visible && segmentId != null && active()) enqueue(text, isFinal);
                } finally {
                    // A synchronous NLU hit can retire this turn immediately. Reserve FIFO
                    // order first, without waiting for the writer or the telemetry recorder.
                    if (isFinal) asrTrace.transcript.publishClaimed(text);
                }
                if (visible) asrTrace.onResult(text, isFinal);
            }

            private void enqueue(String text, boolean isFinal) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("text", text);
                payload.put("isFinal", isFinal);
                GatewayDownlink.putConversation(payload, context);
                downlink.guarded(st.writer, ref, isFinal ? this::deliverable : this::active)
                        .send(st.session, "asr_partial", payload);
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
