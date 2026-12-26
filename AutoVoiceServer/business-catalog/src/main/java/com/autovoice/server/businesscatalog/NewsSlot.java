package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.*;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.CostTicket;
import java.util.function.Consumer;

/** Per-request rendezvous. Captures a single, not-yet-executed final answer. */
public interface NewsSlot {
    String KEY = "news_stream_v1";
    interface Generation {
        void run(Consumer<String> delta) throws Exception;
        default CostLedger.Quote quote() {
            return new CostLedger.Quote(CostLedger.Service.NEWS, 100_000_000L, 1);
        }
        default void run(Consumer<String> delta, CostTicket ticket) throws Exception { run(delta); }
    }
    boolean prepare(Generation generation, Runnable cancel);
}
