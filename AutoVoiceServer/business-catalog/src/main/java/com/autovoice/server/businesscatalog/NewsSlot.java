package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.*;

import com.autovoice.server.contracts.AttemptTicket;
import java.util.function.Consumer;

/** Per-request rendezvous. Captures a single, not-yet-executed final answer. */
public interface NewsSlot extends SessionContext.Attribute {
    String KEY = "news_stream_v1";
    interface Generation {
        void run(Consumer<String> delta) throws Exception;
        default AttemptTicket.Reservation quote() {
            return null; // Gateway supplies the default reservation for legacy generators.
        }
        default void run(Consumer<String> delta, AttemptTicket ticket) throws Exception { run(delta); }
    }
    boolean prepare(Generation generation, Runnable cancel);
}
