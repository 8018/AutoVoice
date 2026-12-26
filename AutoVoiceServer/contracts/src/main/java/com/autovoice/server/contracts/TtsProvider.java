package com.autovoice.server.contracts;

import com.autovoice.server.contracts.cost.CostLedger;

/** TTS Provider SPI：文本 → 音频回复。 */
public interface TtsProvider {
    interface Streaming extends TtsProvider {
        String CAPABILITY = "tts_pcm_v1";
        int MAX_FRAME_BYTES = 16_384;
        /** Signed little-endian 16 kHz mono PCM. Return only after successful completion. */
        void streamPcm(String text, SessionContext ctx, String utteranceId, java.util.function.Consumer<byte[]> sink);

        default void streamPcm(String text, SessionContext ctx, String utteranceId,
                               java.util.function.Consumer<byte[]> sink, StageGate gate) {
            long chars = text == null ? 0 : text.codePointCount(0, text.length());
            var amount = new CostLedger.Amount(chars * 100_000, 0, 0, 0, 0, chars, 1);
            var ticket = gate.reserve(new CostLedger.Quote(CostLedger.Service.SAMBERT, Math.max(1, amount.nanos()), 1));
            streamPcm(text, ctx, utteranceId, sink);
            ticket.settle(amount);
        }
    }

    Reply synthesize(String text, SessionContext ctx);

    default Reply synthesize(String text, SessionContext ctx, String utteranceId, StageGate gate) {
        long chars = text == null ? 0 : text.codePointCount(0, text.length());
        var amount = new CostLedger.Amount(chars * 100_000, 0, 0, 0, 0, chars, 1);
        var ticket = gate.reserve(new CostLedger.Quote(CostLedger.Service.SAMBERT, Math.max(1, amount.nanos()), 1));
        Reply reply = synthesize(text, ctx, utteranceId);
        if (reply != null && "audio".equals(reply.kind())) ticket.settle(amount);
        return reply;
    }

    /**
     * 带 utteranceId 的合成（telemetry 链路贯通，Task 5）：实现类可重写以透传
     * utteranceId（网关 → tts-server → 缓存/合成插桩）；未重写时回退 2 参版
     * （utteranceId 视为空，行为不变）。
     */
    default Reply synthesize(String text, SessionContext ctx, String utteranceId) {
        return synthesize(text, ctx);
    }
}
