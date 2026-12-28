package com.autovoice.server.evaluation;

import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.Reply;

import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One monotonic deadline across setup, queues, model calls and reads. The fixture clock is frozen. */
final class EvaluationGate implements StageGate {
    private final LongSupplier nanos;
    private final long deadline;
    private final Thread owner = Thread.currentThread();
    private volatile boolean closed;

    EvaluationGate(LongSupplier nanos) {
        this.nanos = nanos;
        deadline = nanos.getAsLong() + TimeUnit.SECONDS.toNanos(25);
    }

    boolean expired() { return deadline - nanos.getAsLong() <= 0; }

    long left() {
        if (closed || owner.isInterrupted() || Thread.currentThread().isInterrupted()) return 0;
        return Math.max(0, deadline - nanos.getAsLong());
    }

    @Override public OptionalLong remainingNanos() { return OptionalLong.of(left()); }
    @Override public boolean tryStart() { return left() > 0; }
    @Override public boolean isMetered() { return false; }

    void close() { closed = true; }

    // NavigationTurnService forwards the utterance id through the three-argument overload.
    LlmProvider bind(LlmProvider model) {
        return new LlmProvider() {
            @Override public CompletableFuture<Reply> chat(String text, SessionContext ctx) {
                return chat(text, ctx, null);
            }
            @Override public CompletableFuture<Reply> chat(String text, SessionContext ctx, String id) {
                return model.chat(text, ctx, id, EvaluationGate.this);
            }
        };
    }
}
