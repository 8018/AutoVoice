package com.autovoice.server.speechqwenomni;

import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.asr.StreamingAsrSession;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/** One cancellation handle from the first audio chunk through ASR final and business routing. */
final class HybridInputStream implements OperationSink.Stream {
    private final StreamingAsrSession session;
    private final long timeoutMs;
    private final OnlineAudioSink audio;
    private final BiFunction<String, OnlineAudioSink, CompletableFuture<OnlineSpeechResult>> route;
    private final CompletableFuture<OnlineSpeechResult> result = new CompletableFuture<>();
    private boolean finishing;
    private Runnable abort;

    HybridInputStream(StreamingAsrSession session, long timeoutMs, OnlineAudioSink audio,
                      BiFunction<String, OnlineAudioSink, CompletableFuture<OnlineSpeechResult>> route) {
        this.session = session;
        this.timeoutMs = timeoutMs;
        this.audio = audio;
        this.route = route;
        abort = session::cancel;
        result.whenComplete((value, error) -> {
            Runnable release;
            synchronized (this) {
                release = abort;
                abort = null;
            }
            if (result.isCancelled() && release != null) release.run();
        });
    }

    CompletableFuture<OnlineSpeechResult> result() { return result; }

    @Override public synchronized void append(byte[] chunk) {
        if (!finishing && !result.isDone() && chunk != null && chunk.length > 0) session.append(chunk);
    }

    @Override public CompletableFuture<OnlineSpeechResult> finish(OperationSink documents) {
        OnlineAudioSink output = documents == null ? audio : documents;
        CompletableFuture<String> text;
        synchronized (this) {
            if (finishing || result.isDone()) return result;
            finishing = true;
            try {
                text = session.finishWithin(timeoutMs, TimeUnit.MILLISECONDS);
                abort = () -> text.cancel(true);
            } catch (RuntimeException failure) {
                if (result.completeExceptionally(failure)) session.cancel();
                return result;
            }
        }
        OperationSink.bindFuture(output, result);
        text.whenComplete((transcript, error) -> {
            if (result.isDone()) return;
            if (error != null) result.completeExceptionally(error);
            else if (transcript == null || transcript.isBlank()) {
                result.completeExceptionally(new IllegalStateException("ASR returned blank text"));
            } else dispatch(transcript.trim(), output);
        });
        return result;
    }

    private void dispatch(String text, OnlineAudioSink output) {
        try {
            if (result.isDone()) return;
            var routed = route.apply(text, output);
            synchronized (this) {
                if (!result.isDone()) abort = () -> routed.cancel(true);
                else {
                    routed.cancel(true);
                    return;
                }
            }
            routed.whenComplete((reply, failure) -> {
                if (failure != null) result.completeExceptionally(failure);
                else result.complete(reply);
            });
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
    }

    @Override public void cancel() { result.cancel(true); }
}
