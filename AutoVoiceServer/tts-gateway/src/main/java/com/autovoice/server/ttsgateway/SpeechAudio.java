package com.autovoice.server.ttsgateway;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/** Ordinary 16 kHz mono s16le synthesis only. Hold back 10 ms, never an entire sentence. */
final class SpeechAudio implements Consumer<byte[]> {
    private static final int MIN_PCM_BYTES = 160 * Short.BYTES;
    private final Consumer<byte[]> sink;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private int total;

    SpeechAudio(Consumer<byte[]> sink) {
        this.sink = sink;
    }

    @Override
    public void accept(byte[] bytes) {
        total += bytes.length;
        if (total < MIN_PCM_BYTES) {
            pending.add(bytes);
            return;
        }
        while (!pending.isEmpty()) sink.accept(pending.remove());
        sink.accept(bytes);
    }

    static void checkLength(String format, int bytes) {
        // The provider's standard WAV header contains no samples.
        int pcmBytes = "wav".equals(format) ? bytes - 44 : bytes;
        if (pcmBytes < MIN_PCM_BYTES || (pcmBytes & 1) != 0) {
            throw new IllegalStateException("invalid " + format + " speech audio: " + bytes + " bytes");
        }
    }
}
