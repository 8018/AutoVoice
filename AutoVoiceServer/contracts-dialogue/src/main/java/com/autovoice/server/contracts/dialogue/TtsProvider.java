package com.autovoice.server.contracts.dialogue;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;

/** TTS Provider SPI：文本 → 音频回复。 */
public interface TtsProvider {
    /** Billing is supplied by the admission owner. Never silently bypass a metered call. */
    interface Meter extends StageGate {
        Runnable reserveSpeech(String text);
    }

    private static Runnable admit(StageGate gate, String text) {
        if (gate instanceof Meter meter) return meter.reserveSpeech(text);
        if (gate.isMetered() || !gate.tryPaidStart()) throw new StageGate.Revoked();
        return () -> {};
    }

    interface Streaming extends TtsProvider {
        String CAPABILITY = "tts_pcm_v1";
        int MAX_FRAME_BYTES = 16_384;
        /** Signed little-endian 16 kHz mono PCM. Return only after successful completion. */
        void streamPcm(String text, SessionContext ctx, String utteranceId, java.util.function.Consumer<byte[]> sink);

        default void streamPcm(String text, SessionContext ctx, String utteranceId,
                               java.util.function.Consumer<byte[]> sink, StageGate gate) {
            var settle = TtsProvider.admit(gate, text);
            streamPcm(text, ctx, utteranceId, sink);
            settle.run();
        }
    }

    Reply synthesize(String text, SessionContext ctx);

    default Reply synthesize(String text, SessionContext ctx, String utteranceId, StageGate gate) {
        var settle = TtsProvider.admit(gate, text);
        Reply reply = synthesize(text, ctx, utteranceId);
        if (reply != null && "audio".equals(reply.kind())) settle.run();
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
