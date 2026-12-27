package com.autovoice.server.gateway;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.StageGate;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.TravelPlan;
import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.SessionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.WebSocketSession;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 流式输出端点：audio_reply_*、reply_partial、document_stream 与 news_stream。
 *
 * <p>负责新闻/行程流式资源的挂载与释放（{@code news_start} / {@code travel_start} 的准入），
 * 以及把 provider 的输出 sink 适配成协议帧。所有输出仍通过 {@link TurnOutputPermit}
 * 与 {@link GatewayConnection#travelReady} / {@link GatewayConnection#news} 受本轮许可约束。</p>
 */
final class GatewayStreamEndpoint implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayStreamEndpoint.class);
    private static final String NEWS = NewsSlot.KEY;

    record TravelTimeout(GatewayConnection.Operations operations,
                         java.util.concurrent.CompletableFuture<Void> document) implements Runnable {
        @Override public void run() {
            Thread.startVirtualThread(() -> {
                if (document.complete(null)) operations.cancel();
            });
        }
    }

    private final GatewayDownlink downlink;
    private final OnlineSpeechProvider online;
    private final ScheduledExecutorService scheduler;
    /** 新闻流消费线程池（SynchronousQueue，0 核心，最多 8 线程）。 */
    private final ExecutorService newsWorkers = new ThreadPoolExecutor(
            0, 8, 30, TimeUnit.SECONDS, new SynchronousQueue<>());

    GatewayStreamEndpoint(GatewayDownlink downlink, OnlineSpeechProvider online,
                          ScheduledExecutorService scheduler) {
        this.downlink = downlink;
        this.online = online;
        this.scheduler = scheduler;
    }

    /** 在 audio_start / text_request 的上下文中挂载本轮专属的新闻流端点。 */
    SessionContext attachNews(GatewayConnection st, SessionContext ctx, TurnOutputPermit permit) {
        if (!st.newsEnabled) return ctx;
        // 上游 future 可长期持有 ctx，新闻发送端只在发帧期间借用活跃连接。
        var connection = new java.lang.ref.WeakReference<>(st);
        var delivery = new java.lang.ref.WeakReference<>(downlink);
        var endpoint = new NewsStreamEndpoint(permit, frame -> {
            var current = connection.get();
            var output = delivery.get();
            if (current == null || current.closed || output == null) return;
            if (ctx.attrs().get("newsRequestId") instanceof String requestId) frame.put("requestId", requestId);
            GatewayDownlink.putConversation(frame, ctx);
            output.guarded(current.writer, permit, permit::allowsOutput).send(current.session, "news_stream", frame);
        });
        return ctx.withAttr(NEWS, endpoint);
    }

    /** client 声明的新闻流消费入口：只有在已协商、已 arm 且匹配当前轮许可时才会启动。 */
    void onNewsStart(GatewayConnection st, Map<String, Object> body) {
        String id = stringValue(body.get("utteranceId"));
        if (id != null) {
            var news = st.news.get(id);
            if (news != null && news.start(id, stringValue(body.get("segmentId")),
                    task -> downlink.drain.execute(newsWorkers, () -> {
                        if (!news.active()) { news.stop(); return; }
                        try { news.reserve(st::reserve); }
                        catch (StageGate.Revoked denied) { news.stop(); return; }
                        if (!news.active()) { news.stop(); return; }
                        if (st.lease == null) { task.run(); return; }
                        var timeout = scheduler.schedule(() -> Thread.startVirtualThread(news::stop), 60, TimeUnit.SECONDS);
                        try { task.run(); }
                        finally { timeout.cancel(false); }
                    })))
                st.news.remove(id, news);
        }
    }

    /** 行程流消费入口：本轮必须已签发许可且处于 travelReady 状态。 */
    void onTravelStart(GatewayConnection st, Map<String, Object> payload) {
        String utteranceId = stringValue(payload.get("utteranceId"));
        String segmentId = stringValue(payload.get("segmentId"));
        if (st.ctx == null || utteranceId == null || segmentId == null) return;
        var permit = st.travelReady.get(utteranceId);
        if (permit == null || !segmentId.equals(permit.segmentId())) return;
        for (var owner : st.owners.values()) {
            if (owner.permit() == permit) {
                var operations = owner.operations();
                var document = operations.claimTravel();
                if (document == null) return;
                document.thenRun(() -> st.travelReady.remove(utteranceId, permit));
                permit.revoked().thenRun(operations::finishDocument);
                java.util.function.BooleanSupplier live = () -> !st.closed && operations.documentActive()
                        && st.travelReady.get(utteranceId) == permit;
                java.util.function.Function<AttemptTicket.Reservation, AttemptTicket> reserve = quote -> {
                    if (!live.getAsBoolean()) throw new StageGate.Revoked();
                    var ticket = st.reserve(quote);
                    if (!live.getAsBoolean()) throw new StageGate.Revoked();
                    return ticket;
                };
                boolean dispatched = false;
                try {
                    AttemptTicket first;
                    try { first = reserve.apply(operations.travelQuote()); }
                    catch (StageGate.Revoked denied) { return; }
                    if (st.lease != null) {
                        var timeout = scheduler.schedule(new TravelTimeout(operations, document), 60, TimeUnit.SECONDS);
                        document.thenRun(() -> {
                            timeout.cancel(false);
                            if (scheduler instanceof java.util.concurrent.ScheduledThreadPoolExecutor pool
                                    && timeout instanceof Runnable job) pool.remove(job);
                        });
                    }
                    if (!live.getAsBoolean()) return;
                    dispatched = downlink.drain.trackTravel(() -> operations.admitTravel(
                            () -> online.admitTravel(owner.context(), utteranceId), first, reserve)
                            .whenComplete((ignored, error) -> {
                                operations.finishDocument();
                                if (error != null) operations.cancel();
                            }));
                } finally {
                    if (!dispatched) operations.cancel();
                }
                return;
            }
        }
    }

    /**
     * 在最终 reply 之前激活本轮流式输出资格。新闻暂不可用时按既有协议退化为普通文本回复。
     */
    SegmentPipeline.SegmentResult prepareDelivery(GatewayConnection st, SessionContext ctx,
                                                  String utteranceId, String segmentId,
                                                  SegmentPipeline.SegmentResult result,
                                                  TurnOutputPermit permit) {
        if (result.intent() != null && "news".equals(result.intent().domain())
                && "read_briefing".equals(result.intent().intent())) {
            if (!(ctx.attrs().get(NEWS) instanceof NewsStreamEndpoint news) || !news.arm()) {
                result = new SegmentPipeline.SegmentResult("新闻暂不可用","新闻暂不可用",null,result.asrText());
            } else {
                st.news.put(utteranceId,news);
                permit.revoked().thenRun(() -> {
                    st.news.remove(utteranceId, news);
                    news.stop();
                });
                scheduler.schedule(() -> Thread.startVirtualThread(() -> {
                    if (st.news.remove(utteranceId, news)) news.stop();
                }), 5, TimeUnit.SECONDS);
            }
        }
        if (segmentId != null && TravelPlan.fromIntent(result.intent()).isPresent()) {
            st.travelReady.put(utteranceId, permit);
            permit.revoked().thenRun(() -> st.travelReady.remove(utteranceId, permit));
        }
        return result;
    }

    /** 在线模型的流式音频/文本/文档输出适配器（文档流经 {@link TravelDocumentInterceptor}）。 */
    OnlineAudioSink streamSink(WebSocketSession session, GatewayConnection st, SessionContext context,
                               TurnRef ref, TurnOutputPermit outputPermit) {
        String utteranceId = ref.utteranceId();
        var owner = st.owners.get(ref);
        if (owner == null) {
            // Cleanup raced handoff. A plain NOOP would appear to be an unrestricted legacy caller.
            var revoked = new GatewayConnection.Operations();
            revoked.cancel();
            return (OperationSink) () -> revoked;
        }
        var completion = owner.completion();
        String segmentId = ref.segmentId();
        return new OperationSink() {
            @Override public java.util.function.Consumer<Runnable> cancellationRegistrar() {
                return owner.operations();
            }

            private final long startedAtNanos = System.nanoTime();
            private final TravelDocumentInterceptor documentInterceptor = new TravelDocumentInterceptor(
                    () -> allowed() && outputPermit == st.travelReady.get(utteranceId),
                    (operation, text, speech) -> {
                        if (!allowed() || outputPermit != st.travelReady.get(utteranceId)) return;
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("segmentId", segmentId);
                        payload.put("utteranceId", utteranceId);
                        payload.put("format", "text/markdown");
                        payload.put("operation", operation);
                        payload.put("text", text);
                        if (!speech.isBlank()) payload.put("speakText", speech);
                        GatewayDownlink.putConversation(payload, context);
                        downlink.guarded(st.writer, ref, this::allowed).send(session, "document_stream", payload);
                        if ("complete".equals(operation) || "error".equals(operation)) {
                            st.travelReady.remove(utteranceId, outputPermit);
                            owner.operations().finishDocument();
                            if ("error".equals(operation)) st.cancelProvider(st.owners.get(ref));
                        }
                    });

            private boolean allowed() {
                return !st.closed && outputPermit.allowsOutput();
            }

            private boolean modelSpeechAllowed() {
                return allowed() && completion.active() && !st.navigation.proposals() && st.turns.snapshot().processing() == ref;
            }

            @Override
            public void onStart(int sampleRate, int channels, String encoding) {
                if (!modelSpeechAllowed()) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("mime", "audio/pcm");
                payload.put("sampleRate", sampleRate);
                payload.put("channels", channels);
                payload.put("encoding", encoding);
                GatewayDownlink.putConversation(payload, context);
                completion.streamHead(out -> out.send(session, "audio_reply_start", payload));
            }

            @Override
            public void onChunk(byte[] pcm) {
                if (modelSpeechAllowed() && pcm.length > 0)
                    completion.streamContent(out -> out.sendBinary(session, pcm));
            }

            @Override
            public void onReplyText(String text, boolean isFinal) {
                if (!modelSpeechAllowed() || segmentId == null || text == null || text.isBlank()) return;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                payload.put("text", text);
                payload.put("isFinal", isFinal);
                GatewayDownlink.putConversation(payload, context);
                completion.streamContent(out -> out.send(session, "reply_partial", payload));
            }

            @Override public void onDocument(String operation, String text) {
                documentInterceptor.accept(operation, text);
            }

            @Override
            public void onComplete(String speakText, Intent intent) {
                onComplete(speakText, intent, "");
            }

            @Override
            public void onComplete(String speakText, Intent intent, String asrText) {
                if (!modelSpeechAllowed()) return;
                if (GatewayTurnOutputSupport.invalidTravel(intent)) {
                    intent = null;
                    speakText = GatewayTurnOutputSupport.INVALID_TRAVEL;
                }
                if (GatewayNavigationGuards.navigation(intent)) {
                    intent = null;
                    speakText = "当前连接不支持在线导航。";
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("segmentId", segmentId);
                if (speakText != null && !speakText.isBlank()) payload.put("speakText", speakText);
                if (intent != null) {
                    payload.put("intent", intent);
                }
                if (asrText != null && !asrText.isBlank()) payload.put("asrText", asrText);
                GatewayDownlink.putConversation(payload, context);
                completion.result(out -> out.send(session, "audio_reply_end", payload));
            }

            @Override
            public void onError(Throwable error) {
                if (!allowed() || st.turns.snapshot().processing() != ref) return;
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                LOG.warn("ONLINE_STREAM_ABORTED elapsedMs={}", elapsedMs);
                completion.error(out -> out.sendError(session, context, "ONLINE_STREAM_ABORTED",
                        "online audio stream aborted", segmentId));
            }
        };
    }

    private static String stringValue(Object value) {
        return value instanceof String text ? text : null;
    }

    @Override
    public void close() {
        newsWorkers.shutdownNow();
    }
}
