package com.autovoice.server.speechqwenomni;

import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.SessionContext;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Only the business continuation and scoped lifecycle are available to the hybrid router. */
public interface BusinessSpeechDelegate {
    CompletableFuture<OnlineSpeechResult> completeBusinessText(
            String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink);

    void cancel(SessionContext context, String utteranceId);

    void admitTravel(SessionContext context, String utteranceId);

    @FunctionalInterface
    interface Completion {
        CompletableFuture<OnlineSpeechResult> complete(
                String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink);
    }

    /** Bind a business provider without importing its implementation into the speech router. */
    static BusinessSpeechDelegate bind(OnlineSpeechProvider lifecycle, Completion completion) {
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(completion, "completion");
        return new BusinessSpeechDelegate() {
            @Override public CompletableFuture<OnlineSpeechResult> completeBusinessText(
                    String text, SessionContext context, String id, String asrText, OnlineAudioSink sink) {
                return completion.complete(text, context, id, asrText, sink);
            }

            @Override public void cancel(SessionContext context, String id) { lifecycle.cancel(context, id); }
            @Override public void admitTravel(SessionContext context, String id) { lifecycle.admitTravel(context, id); }
        };
    }
}
