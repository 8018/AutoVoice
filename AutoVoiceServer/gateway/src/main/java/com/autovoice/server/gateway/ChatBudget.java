package com.autovoice.server.gateway;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.CostLedger.Quote;
import com.autovoice.server.contracts.cost.CostLedger.Service;
import com.autovoice.server.contracts.AttemptTicket;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.autovoice.server.businesscatalog.speech.RealtimeChatSink.RESPONSE_RESERVATION_NANOS;

/** One generation. No database work under the bridge or segment monitor. */
final class ChatBudget {
    private final Function<Quote, AttemptTicket> reserve;
    private AttemptTicket first;
    private long start;
    private int remaining;

    ChatBudget(Function<Quote, AttemptTicket> reserve) { this.reserve = reserve; }

    void begin(Service service) {
        // The ledger adds the independent transcription hold atomically with this segment.
        AttemptTicket ticket = reserve.apply(new Quote(service, RESPONSE_RESERVATION_NANOS, 1));
        synchronized (this) {
            first = ticket; // Unused previous segment is not refunded or reused.
            start = System.nanoTime();
            remaining = 60 * 32_000;
            notifyAll();
        }
    }

    synchronized boolean accept(int bytes) {
        if (bytes > remaining || expired()) return false;
        remaining -= bytes;
        return true;
    }

    AttemptTicket response() {
        synchronized (this) {
            if (expired()) {
                // The renewal worker may still be committing. Only the event worker waits.
                try { wait(2_000); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new StageGate.Revoked();
                }
                if (expired()) throw new StageGate.Revoked();
            }
            if (first != null) {
                AttemptTicket result = first;
                first = null;
                return result;
            }
        }
        return reserve.apply(new Quote(Service.CHAT_EXTRA, RESPONSE_RESERVATION_NANOS, 0));
    }

    private boolean expired() { return System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(60); }
}
