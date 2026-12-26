package com.autovoice.server.gateway;

import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.arbitration.DecisionEntry;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechStream;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.gateway.GatewayTurnCoordinator.SegmentWork;
import com.autovoice.server.nlu.NluService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/** Executes admitted audio/text work. Admission and completion cleanup stay with the coordinator. */
record GatewaySegmentProcessor(GatewayDownlink downlink, GatewayTextEndpoint textEndpoint,
                               GatewayStreamEndpoint streams, GatewayHandshakeHandler connections,
                               BusinessDialogue businessDialogue, NluService nlu, GatewayTurnRetention retention,
                               BiConsumer<GatewayConnection, TurnRef> confirmFinalAsr) {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayTurnCoordinator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    OnlineAsrSink asrSink(GatewayConnection st, SessionContext context,
                          TurnRef ref, TurnOutputPermit outputPermit, AsrTurnTrace asrTrace) {
        return GatewayTurnOutputSupport.createAsrSink(
                downlink,
                connections::isCurrent,
                confirmFinalAsr,
                st, context, ref, outputPermit, asrTrace);
    }

    /**
     * 工作线程执行段处理：只读快照（不回写当前采集），
     * Dispatch through the connection writer.
     * 已全部入队（arbiter 胜方恒先 sink.log 后 complete，迟到者被 CAS 拒绝），drain 无竞态。
     */
    void process(GatewayConnection st, SegmentWork work) {
        WebSocketSession session = st.session;
        byte[] pcm = work.pcm();
        SessionContext ctx = work.ctx();
        String utteranceId = work.utteranceId();
        String segmentId = work.segmentId();
        OnlineSpeechStream inputStream = work.inputStream();
        if (!work.completion().begin()) {
            GatewayConnection.cancelStream(inputStream);
            return;
        }
        var turnKey = GatewayTurnRetention.key(st, utteranceId);
        if (retention.completed(turnKey)) {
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
                        LOG.warn("streaming ASR finish failed; turn will not be replayed as batch");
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
                LOG.warn("text request failed: TEXT_PROCESS_FAILED");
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
            confirmFinalAsr.accept(st, work.ref());
        }
        if (result == null || !work.outputPermit().allowsOutput()) {
            // 会话层已撤销输出：不缓存、不下发决策、不回复；候选仍自然完成。
            return;
        }
        result = GatewayTurnOutputSupport.sanitizeResult(st, work, ctx, result);
        if (!work.outputPermit().allowsOutput() || st.closed) return;
        retention.markCompleted(turnKey);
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
    }

}
