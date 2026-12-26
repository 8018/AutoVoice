package com.autovoice.server.contracts.dialogue;

import com.autovoice.server.contracts.*;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class TtsProviderMeterTest {
    @Test void bothPathsObtainOneReservationPerAttemptAndSettleOnlyCompletedAudio() {
        var calls = new ArrayList<String>();
        var meter = new TtsProvider.Meter() {
            public boolean tryStart() { return true; }
            public Runnable reserveSpeech(String text) {
                calls.add("reserve " + text);
                return () -> calls.add("settle " + text);
            }
        };
        var provider = new TtsProvider.Streaming() {
            public Reply synthesize(String text, SessionContext context) {
                return text.isEmpty() ? null : Reply.ofAudio("audio/wav", new byte[]{1});
            }
            public void streamPcm(String text, SessionContext context, String id, Consumer<byte[]> sink) {
                sink.accept(new byte[]{1, 2});
            }
        };
        assertThrows(StageGate.Revoked.class, () -> provider.synthesize("x", null, "id", () -> true));
        assertNull(provider.synthesize("", null, "id", meter));
        assertNotNull(provider.synthesize("a", null, "id", meter));
        assertThrows(IllegalStateException.class, () -> provider.streamPcm("b", null, "id", bytes -> {
            throw new IllegalStateException("lost");
        }, meter));
        provider.streamPcm("b", null, "id", bytes -> {}, meter);
        assertEquals(List.of("reserve ", "reserve a", "settle a", "reserve b", "reserve b", "settle b"), calls);
    }
}
