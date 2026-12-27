package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.ActionPolicy;
import com.autovoice.server.safety.ContentSafety;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.businesscatalog.speech.OnlineTextProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Explicit text input boundary. No PCM, ASR events, or audio-only arbitration is fabricated. */
final class GatewayTextEndpoint {
    static final String CAPABILITY = "text_recognition_v1";
    private static final int MAX_TEXT_LENGTH = 2_000;
    private static final int MAX_ID_LENGTH = 128;
    private static final boolean TIMING = Boolean.getBoolean("autovoice.gateway.measureText");
    // Match the cloud speech outer bound; the device reserves a further 5s for delivery.
    private static final long PROCESS_TIMEOUT_SECONDS = 45;

    private final OnlineTextProvider provider;

    GatewayTextEndpoint(OnlineTextProvider provider) {
        this.provider = provider;
    }

    boolean supported() {
        return provider != null;
    }

    TextRequest validate(Map<String, Object> payload, SessionContext context) {
        if (!supported()) throw new InvalidTextRequest("UNSUPPORTED_CAPABILITY", "text input is not supported");
        if (context == null) throw new InvalidTextRequest("BAD_SESSION", "hello is required first");
        if (!Objects.equals(payload.get("sessionId"), context.sessionId())) {
            throw new InvalidTextRequest("BAD_SESSION", "sessionId does not match this connection");
        }
        String requestId = identity(payload.get("requestId"), "requestId");
        String utteranceId = identity(payload.get("utteranceId"), "utteranceId");
        String segmentId = identity(payload.get("segmentId"), "segmentId");
        if (!(payload.get("text") instanceof String text) || text.isBlank()
                || text.length() > MAX_TEXT_LENGTH) {
            throw new InvalidTextRequest("BAD_TEXT_REQUEST", "text must contain 1-2000 characters");
        }
        if (!"text".equals(payload.get("inputSource"))
                || !(payload.get("contextVersion") instanceof Number version)
                || version.intValue() != 1 || version.doubleValue() != 1.0
                || !(payload.get("context") instanceof Map<?, ?> extra) || !extra.isEmpty()) {
            throw new InvalidTextRequest("BAD_TEXT_REQUEST", "unsupported input source or context version");
        }
        if (!Objects.equals(payload.get("language"), context.language())) {
            throw new InvalidTextRequest("BAD_TEXT_REQUEST", "language does not match this session");
        }
        BusinessContext businessContext = null;
        if (payload.containsKey("businessContext")) {
            try {
                businessContext = BusinessContext.parse(payload.get("businessContext"));
                for (String field : java.util.List.of("navigationSelectionId","navigationTaskId","navigationTaskRevision","navigationInteractionId","taskDialogVersion"))
                    if(payload.containsKey(field)) throw new IllegalArgumentException("mixed legacy context");
            } catch (IllegalArgumentException invalid) {
                throw new InvalidTextRequest("BAD_TEXT_REQUEST", "invalid business context");
            }
        }
        return new TextRequest(requestId, utteranceId, segmentId, text.strip(), businessContext);
    }

    SegmentPipeline.SegmentResult process(TextRequest request, SessionContext context,
                                          CompletableFuture<?> stopWaiting, OnlineAudioSink sink) {
        return process(request, context, stopWaiting, sink, com.autovoice.server.nlu.NluService.NONE, null, null);
    }

    SegmentPipeline.SegmentResult process(TextRequest request, SessionContext context,
            CompletableFuture<?> stopWaiting, OnlineAudioSink sink,
            com.autovoice.server.nlu.NluService nlu, com.autovoice.server.arbitration.RaceArbiter arbiter,
            TurnDeadline deadline) {
        if (stopWaiting.isDone()) return null;
        long start = System.nanoTime();
        var nluEnd = TIMING ? new java.util.concurrent.atomic.AtomicLong() : null;
        var modelEnd = TIMING ? new java.util.concurrent.atomic.AtomicLong() : null;
        var candidate = nlu.validated(request.utteranceId(), request.text(),
                com.autovoice.server.contracts.TurnContext.from(context));
        if (TIMING) candidate = candidate.whenComplete((v,e) -> nluEnd.set(System.nanoTime()));
        long submitted = System.nanoTime();
        SessionContext inputContext = ActionPolicy.beginTurn(
                ContentSafety.cleanMemory(context).withAttr("businessContext", request.businessContext()));
        boolean denied = ContentSafety.blockedInput(request.text(), inputContext);
        long reviewed = System.nanoTime();
        if (deadline != null && deadline.remainingNanos() == 0) return null;
        CompletableFuture<OnlineSpeechResult> future = denied
                ? CompletableFuture.completedFuture(new OnlineSpeechResult(Reply.ofText(ContentSafety.REFUSAL), ""))
                : provider.processText(
                request.text(), inputContext, request.utteranceId(), OperationSink.documents(sink));
        if (TIMING) future = future.whenComplete((v,e) -> modelEnd.set(System.nanoTime()));
        CompletableFuture<?> selected = future;
        if (arbiter != null) {
            var decision = arbiter.decide(candidate.thenApply(hit -> hit.orElse(null)),
                    future.thenApply(OnlineSpeechResult::reply), context, request.utteranceId(), request.segmentId());
            selected = decision.thenApply(d -> "nlu_won".equals(d.reason())
                    ? SegmentPipeline.SegmentResult.command(d, "") : new OnlineSpeechResult(d.reply(), ""));
        }
        // Gateway calls already have a queue-inclusive alarm that wakes stopWaiting.
        // Keep the original standalone guard without restarting it on dequeue.
        if (deadline == null) selected.orTimeout(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Object settled = CompletableFuture.anyOf(selected, stopWaiting).join();
        if (stopWaiting.isDone()) return null;
        if (TIMING) {
            long end = System.nanoTime();
            long n = nluEnd.get(), m = modelEnd.get();
            // Overlapping branches. Report only durations, never the request or identifiers.
            System.out.printf("TEXT_US %d %d %d %d %d %d %d%n",
                    (submitted-start)/1000, (reviewed-submitted)/1000, n==0 ? -1 : (n-start)/1000,
                    denied || m==0 ? -1 : (m-reviewed)/1000, (end-Math.max(n,m))/1000,
                    (end-start)/1000, denied ? 1 : 0);
        }
        if (settled instanceof SegmentPipeline.SegmentResult command) return command;
        if (!(settled instanceof OnlineSpeechResult result)) return null;
        Reply reply = result.reply();
        // A text provider cannot opt into native supplier moderation by returning an audio payload.
        if ("audio".equals(reply.kind())) return SegmentPipeline.refusal();
        if (!OperationSink.active(sink)) return null;
        reply = ActionPolicy.current(request.text(), inputContext).guard(reply);
        return new SegmentPipeline.SegmentResult(reply.text(), reply.speakText(), reply.intent(), "",
                reply.mime(), reply.data(), false, null, 0L, reply.dialogue(), reply.navigation());
    }

    SegmentPipeline.SegmentResult process(TextRequest request, SessionContext context,
                                          CompletableFuture<?> stopWaiting) {
        return process(request, context, stopWaiting, OnlineAudioSink.NOOP);
    }

    private static String identity(Object value, String field) {
        if (!(value instanceof String id) || id.isBlank() || id.length() > MAX_ID_LENGTH
                || !id.matches("[A-Za-z0-9_-]+")) {
            throw new InvalidTextRequest("BAD_TEXT_REQUEST", field + " must be a simple nonblank ID");
        }
        return id;
    }

    record TextRequest(String requestId, String utteranceId, String segmentId, String text, BusinessContext businessContext) {
        TextRequest(String requestId,String utteranceId,String segmentId,String text) { this(requestId,utteranceId,segmentId,text,null); }
    }

    static final class InvalidTextRequest extends IllegalArgumentException {
        private final String code;

        InvalidTextRequest(String code, String message) {
            super(message);
            this.code = code;
        }

        String code() { return code; }
    }
}
