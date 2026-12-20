package com.autovoice.server.contracts;

/** Optional turn capability. Register only an exact operation, never a lookup by business ID. */
public interface OperationSink extends OnlineAudioSink {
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
