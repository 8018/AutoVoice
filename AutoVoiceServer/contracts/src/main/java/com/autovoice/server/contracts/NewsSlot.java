package com.autovoice.server.contracts;

import java.util.function.Consumer;

/** Per-request rendezvous. Captures a single, not-yet-executed final answer. */
public interface NewsSlot {
    String KEY = "news_stream_v1";
    interface Generation { void run(Consumer<String> delta) throws Exception; }
    boolean prepare(Generation generation, Runnable cancel);
}
