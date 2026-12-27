package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.nlu.NluService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.concurrent.RejectedExecutionException;
import java.util.Map;
import java.util.Objects;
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

    private final GatewayDownlink downlink;
    private final OnlineSpeechProvider online;
    private final GatewayTextEndpoint textEndpoint;
    private final GatewayStreamEndpoint streams;
    private final GatewayHandshakeHandler connections;
    private final GatewayDialogueEndpoint dialogueEndpoint;
    private final GatewayInputContext inputContext;
    private final ScheduledExecutorService scheduler;
    private final TelemetryRecorder recorder;
    private final int maxAudioBytes;

    /** D12a 排空闸门:排空期间拒绝新连接;在途工作计数用于排空判定。 */
    private volatile boolean draining;
    private final long drainTimeoutMs;

    private final GatewayTurnRetention retention;
    private final GatewaySegmentProcessor processor;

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
        this.textEndpoint = textEndpoint;
        this.streams = streams;
        this.connections = connections;
        this.dialogueEndpoint = dialogueEndpoint;
        this.retention = new GatewayTurnRetention(scheduler);
        this.processor = new GatewaySegmentProcessor(downlink, textEndpoint, streams, connections, businessDialogue,
                nlu, retention, (st, ref) -> confirm(st, ref, TurnAdmission.Evidence.FINAL_ASR));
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
        retention.clear();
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
                LOG.warn("streaming ASR append failed; batch fallback on audio_end");
            }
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
            boolean retry = validSession && validFormat && GatewayTurnRetention.inFlight(st, id, segment, null);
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
        if (retention.completed(st, id)) {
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
                context = ActionPolicy.beginTurn(streams.attachNews(st, context, registration.permit()));
                var owner = claim(st, registration.ref(), context, registration.permit(), legacy);
                st.owners.put(registration.ref(), owner);
                previous = st.capture;
                var trace = new AsrTurnTrace(st.scopeRecorder(recorder), id, providerId,
                        com.autovoice.server.businesscatalog.NavigationTurns.protects(context));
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
                    processor.asrSink(st, context, input.ref, input.owner.permit(), input.trace));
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
            LOG.warn("streaming ASR start failed; batch fallback on audio_end");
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
        if (GatewayTurnRetention.inFlight(st, request.utteranceId(), request.segmentId(), request.requestId())) return;
        var reservation = retention.reserveText(st, request.requestId());
        if (reservation == null) {
            downlink.rejectInput(st, st.ctx, "DUPLICATE_REQUEST", "request already accepted",
                    request.segmentId(), request.requestId(), true);
            return;
        }
        boolean accepted = false;
        try {
            if (retention.completed(st, request.utteranceId())) {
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
            retention.release(reservation, true);
        } finally {
            if (!accepted) retention.release(reservation, false);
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
        GatewayDialogueEventHandler.handle(downlink, dialogueEndpoint, connections::isCurrent, this::cancel, st, payload);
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
            retention.schedulePermitCleanup(st, slot.ref());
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

    private void processSegment(GatewayConnection st, SegmentWork work) {
        try {
            processor.process(st, work);
        } finally {
            work.completion().discard();
            apply(st, st.turns.finish(work.ref(), TurnAdmission.Outcome.COMPLETE));
        }
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }

    record SegmentWork(TurnRef ref, byte[] pcm, SessionContext ctx, String utteranceId, String segmentId,
                       OnlineSpeechStream inputStream, TurnOutputPermit outputPermit,
                       AsrTurnTrace asrTrace, GatewayTextEndpoint.TextRequest textRequest,
                       TurnCompletion completion, TurnDeadline deadline) {}
}
