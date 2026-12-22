package com.autovoice.server.contracts;

import com.autovoice.server.contracts.invite.CostLedger;
import com.autovoice.server.contracts.invite.CostTicket;

/** Optional turn capability. Register only an exact operation, never a lookup by business ID. */
public interface OperationSink extends OnlineAudioSink {
    /** The same registrar follows a turn through document-only and gated sinks. */
    interface Authority extends java.util.function.Consumer<Runnable>, StageGate {
        boolean active();
        default boolean tryStart() { return commit(() -> {}); }
        /** Only short local state changes, never network calls or future callbacks. */
        boolean commit(Runnable change);
        boolean prepareTravel(Travel operation, Runnable register);
    }

    interface Travel {
        /** Completes on worker exit, including submission failure. */
        java.util.concurrent.CompletionStage<Void> admit();
        /** First attempt was prepaid by the gateway. Each subsequent outbound call needs a new grant. */
        default java.util.concurrent.CompletionStage<Void> admit(java.util.function.BooleanSupplier nextAttempt) {
            return admit();
        }
        default CostLedger.Quote firstQuote() {
            return new CostLedger.Quote(CostLedger.Service.TRAVEL, 100_000_000L, 1);
        }
        default java.util.concurrent.CompletionStage<Void> admit(CostTicket first,
                java.util.function.Function<CostLedger.Quote, CostTicket> reserve) {
            return admit(() -> {
                try { reserve.apply(firstQuote()); return true; }
                catch (StageGate.Revoked denied) { return false; }
            });
        }
        void cancel();
    }

    static Authority authority(OnlineAudioSink sink) {
        return registrar(sink) instanceof Authority owner ? owner : null;
    }

    /** Forward admission without registering another cancellation target. */
    interface StageSource extends OnlineAudioSink {
        StageGate stages();
    }

    static StageGate stages(OnlineAudioSink sink) {
        if (sink instanceof StageSource source) return source.stages();
        var owner = authority(sink);
        return owner == null ? StageGate.OPEN : owner;
    }

    /** Document lifetime may extend beyond the model deadline. Use stages(sink) for model work. */
    static boolean active(OnlineAudioSink sink) {
        var owner = authority(sink);
        return owner == null || owner.active();
    }

    static boolean commit(OnlineAudioSink sink, Runnable change) {
        var owner = authority(sink);
        if (owner != null) return owner.commit(change);
        change.run();
        return true;
    }

    static <T> java.util.concurrent.CompletableFuture<T> revoked() {
        return java.util.concurrent.CompletableFuture.failedFuture(new java.util.concurrent.CancellationException());
    }

    /** Streaming ASR receives the processing capability only on handoff, never during capture. */
    interface Stream extends OnlineSpeechStream {
        java.util.concurrent.CompletableFuture<OnlineSpeechResult> finish(OperationSink documents);

        @Override default java.util.concurrent.CompletableFuture<OnlineSpeechResult> finish() {
            return finish(null);
        }
    }

    /** The registrar must remain usable after the output stream detaches. */
    java.util.function.Consumer<Runnable> cancellationRegistrar();

    static java.util.function.Consumer<Runnable> registrar(OnlineAudioSink sink) {
        return sink instanceof OperationSink owner ? owner.cancellationRegistrar() : ignored -> {};
    }

    static void bind(OnlineAudioSink sink, Runnable cancel) {
        registrar(sink).accept(cancel);
    }

    static void bindFuture(OnlineAudioSink sink, java.util.concurrent.CompletableFuture<?> future) {
        if (!(sink instanceof OperationSink owner)) return;
        var handle = new java.util.concurrent.atomic.AtomicReference<>(future);
        future.whenComplete((value, error) -> handle.set(null));
        owner.cancellationRegistrar().accept(() -> {
            var active = handle.getAndSet(null);
            if (active != null) active.cancel(true);
        });
    }

    static OperationSink documents(OnlineAudioSink sink) {
        return new OperationSink() {
            @Override public java.util.function.Consumer<Runnable> cancellationRegistrar() { return registrar(sink); }
            @Override public void onDocument(String operation, String text) { sink.onDocument(operation, text); }
        };
    }
}
