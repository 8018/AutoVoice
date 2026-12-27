package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.TravelPlan;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.OnlineAsrSink;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.safety.ContentSafety;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Safety filtering, result normalization, and ASR partial/final downlink sink for turn execution. */
final class GatewayTurnOutputSupport {
    private GatewayTurnOutputSupport() {}

    static final String INVALID_TRAVEL = "请提供目的地和一至三天的行程天数。";

    static boolean invalidTravel(Intent intent) {
        return intent != null && "travel".equals(intent.domain()) && "plan_guide".equals(intent.intent())
                && TravelPlan.fromIntent(intent).isEmpty();
    }

    static SegmentPipeline.SegmentResult sanitizeResult(
            GatewayConnection st,
            GatewayTurnCoordinator.SegmentWork work,
            SessionContext ctx,
            SegmentPipeline.SegmentResult result) {
        if (!result.traditionalNlu() && result.audio() == null && !result.streamed() && blockedResult(result, ctx)) {
            st.cancelProvider(st.owners.get(work.ref()));
            result = SegmentPipeline.refusal();
        }
        if (invalidTravel(result.intent())) {
            st.cancelProvider(st.owners.get(work.ref()));
            return new SegmentPipeline.SegmentResult(INVALID_TRAVEL, INVALID_TRAVEL, null, result.asrText());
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
        return result;
    }

    static boolean blockedResult(SegmentPipeline.SegmentResult result, SessionContext ctx) {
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
    static OnlineAsrSink createAsrSink(
            GatewayDownlink downlink,
            Predicate<GatewayConnection> isCurrentConnection,
            BiConsumer<GatewayConnection, TurnRef> confirmFinalAsr,
            GatewayConnection st,
            SessionContext context,
            TurnRef ref,
            TurnOutputPermit outputPermit,
            AsrTurnTrace asrTrace) {
        String segmentId = ref.segmentId();
        return new OnlineAsrSink() {
            private final AtomicBoolean turnEstablishedSent = new AtomicBoolean();

            private boolean deliverable() {
                return !st.closed && isCurrentConnection.test(st) && outputPermit.allowsOutput();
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
                    if (isFinal) confirmFinalAsr.accept(st, ref);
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
}
