package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class TravelDocumentInterceptorTest {
    @Test void partialSensitiveSentenceNeverLeavesServer() {
        var frames = new ArrayList<String>();
        var gate = new TravelDocumentInterceptor(() -> true, (op, body) -> frames.add(op + ":" + body));
        gate.accept("start", "");
        gate.accept("delta", "普通开头，谈种");
        gate.accept("delta", "族歧视");
        assertFalse(gate.accept("complete", ""));
        assertEquals(List.of("start:", "error:不支持这个问题，换个别的吧。"), frames);
        assertFalse(gate.accept("delta", "late"));
    }

    @Test void startsOnlyAfterBusinessAdmissionAndStreamsInOrder() {
        AtomicBoolean admitted = new AtomicBoolean();
        List<String> frames = new ArrayList<>();
        var interceptor = new TravelDocumentInterceptor(admitted::get,
                (operation, text) -> frames.add(operation + ":" + text));
        assertFalse(interceptor.accept("start", ""));
        assertFalse(interceptor.accept("delta", "early"));
        admitted.set(true);
        assertTrue(interceptor.accept("start", ""));
        assertTrue(interceptor.accept("delta", "# 北"));
        assertTrue(interceptor.accept("delta", "京攻略"));
        assertTrue(interceptor.accept("complete", ""));
        assertEquals(List.of("start:", "delta:# 北京攻略", "complete:"), frames);
    }

    @Test void releasesReviewedSpeechBeforeCompletionAndStopsOnSplitRisk() {
        var frames = new ArrayList<String>();
        var gate = new TravelDocumentInterceptor(() -> true,
                (op, raw, speech) -> frames.add(op + ":" + raw + ":" + speech));
        gate.accept("start", "");
        gate.accept("delta", "上午去**公园**。下午谈种");
        assertEquals("delta:上午去**公园**。:上午去公园。", frames.get(1));
        gate.accept("delta", "族歧视。");
        assertEquals("error:不支持这个问题，换个别的吧。:", frames.get(2));
        assertFalse(gate.accept("delta", "不要下发"));
        assertFalse(gate.accept("complete", ""));
        assertEquals(3,frames.size());
    }

    @Test void revocationAndTerminalStateRejectLateContent() {
        AtomicBoolean admitted = new AtomicBoolean(true);
        List<String> frames = new ArrayList<>();
        var interceptor = new TravelDocumentInterceptor(admitted::get,
                (operation, text) -> frames.add(operation));
        assertTrue(interceptor.accept("start", ""));
        admitted.set(false);
        assertFalse(interceptor.accept("delta", "stale"));
        admitted.set(true);
        assertTrue(interceptor.accept("error", "failed"));
        assertFalse(interceptor.accept("delta", "late"));
        assertEquals(List.of("start", "error"), frames);
    }

    @Test void malformedSequenceAndOversizeAreBlocked() {
        var interceptor = new TravelDocumentInterceptor(() -> true, (operation, text) -> {});
        assertFalse(interceptor.accept("delta", "early"));
        assertTrue(interceptor.accept("start", ""));
        assertFalse(interceptor.accept("start", ""));
        assertFalse(interceptor.accept("delta", "x".repeat(24_001)));
        assertFalse(interceptor.accept("unknown", ""));
        assertTrue(interceptor.accept("complete", ""));
        assertFalse(interceptor.accept("complete", ""));
    }
}
