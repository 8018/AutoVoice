package com.autovoice.server.llm;

import com.autovoice.server.contracts.cost.CostLedger.Amount;
import java.io.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BillingReceiptTest {
    private static final String USAGE = "{\"prompt_tokens\":500,\"completion_tokens\":2}";
    private static final String FINAL = "{\"choices\":[],\"usage\":" + USAGE + "}";
    private final List<Amount> payments = new ArrayList<>();

    private void generate(String frames, boolean cancel) throws IOException {
        var wire = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: " + frames + "\n\ndata: [DONE]\n\n";
        var call = new ModelTransport.Call() {
            private boolean cancelled;
            public ModelTransport.Response execute() { return new ModelTransport.Result(200, new StringReader(wire)); }
            public void cancel() { cancelled = true; }
            public boolean isCanceled() { return cancelled; }
        };
        NewsStreamGenerator.generate(call, text -> {
            assertEquals("ok", text);
            if (cancel) call.cancel();
        }, receipt -> payments.add((Amount) receipt));
    }

    @Test void normalAndInvalidCounters() throws Exception {
        for (var input : List.of("-1", "null", "500.0", "\"1\"", "2147483648"))
            generate(FINAL.replace("500", input), false);
        generate(FINAL + "\n\ndata: " + FINAL, false);
        generate(FINAL + "\n\ndata: {\"usage\":null}", false);
        assertTrue(payments.isEmpty());
        generate(FINAL, false);
        assertEquals(List.of(new Amount(1_016_000, 500, 2, 0, 0, 0, 1, 0)), payments);
    }

    @Test void rejectDuplicatesAndSecondJsonValuesBeforeTreeConstruction() {
        for (var bad : List.of(FINAL.replace("500", "500,\"prompt_tokens\":1"),
                FINAL.replace("500", "500,\"prompt_tokens\":500"),
                FINAL.replace("500", "500,\"completion_tokens\":1"),
                FINAL.replace(USAGE, "null,\"usage\":" + USAGE),
                FINAL + " {}", FINAL + " null", FINAL + FINAL)) {
            assertThrows(IOException.class, () -> generate(bad, false), bad);
            assertThrows(IOException.class, () -> DeepSeekMessageSupport.parseAndValidateResponse(
                    bad.replace("[]", "[{\"message\":{\"content\":\"ok\"}}]")), bad);
            assertTrue(payments.isEmpty());
        }
    }

    @Test void cancelledCallWithBufferedFinalReceiptKeepsReservation() {
        assertThrows(CancellationException.class, () -> generate(FINAL, true));
        assertTrue(payments.isEmpty());
    }

    @Test void invalidFramePermanentlyClosesSettlementAndCompletionIsOneShot() throws IOException {
        var receipt = new DeepSeekPricing.StreamReceipt();
        receipt.read(FINAL);
        assertThrows(IOException.class, () -> receipt.read(FINAL + " {}"));
        receipt.complete(amount -> fail());
        var valid = new DeepSeekPricing.StreamReceipt();
        valid.read(FINAL);
        valid.complete(amount -> payments.add((Amount) amount));
        valid.complete(amount -> fail());
        assertEquals(1, payments.size());
    }

    @Test void timeoutDoesNotCreateAReceipt() {
        var call = new ModelTransport.Call() {
            public ModelTransport.Response execute() throws IOException { throw new java.net.SocketTimeoutException(); }
            public void cancel() {}
            public boolean isCanceled() { return false; }
        };
        assertThrows(IOException.class, () -> NewsStreamGenerator.generate(call, text -> fail(),
                receipt -> payments.add((Amount) receipt)));
        assertTrue(payments.isEmpty());
    }

    @Test void contradictoryCacheCountsAndDuplicateReceiptsKeepTheHold() throws IOException {
        for (var field : List.of("prompt_cache_hit_tokens", "prompt_cache_miss_tokens", "total_tokens")) {
            generate(FINAL.replace("500", "500,\"" + field + "\":503"), false);
        }
        generate(FINAL + "\n\ndata: " + FINAL, false);
        assertTrue(payments.isEmpty());
    }
}
