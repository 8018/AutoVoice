package com.autovoice.server.speechqwenomni;

import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.BusinessSpeechDelegate;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.LlmProvider;

import java.util.concurrent.CompletableFuture;

/** Minimal business model for routing tests. Real composition is exercised in :app. */
final class HybridFixture {
    static HybridBusinessChatSpeechProvider create(AsrProvider asr, LlmProvider model, OnlineSpeechProvider chat) {
        return create(asr, model, chat, LocationContextEnricher.NONE);
    }

    static HybridBusinessChatSpeechProvider create(AsrProvider asr, LlmProvider model,
            OnlineSpeechProvider chat, LocationContextEnricher location) {
        var business = new BusinessSpeechDelegate() {
            @Override public CompletableFuture<OnlineSpeechResult> completeBusinessText(
                    String text, SessionContext context, String id, String asrText, OnlineAudioSink sink) {
                var source = model.chat(text, context);
                var result = source.thenApply(reply -> new OnlineSpeechResult(reply, asrText));
                result.whenComplete((ignored, error) -> {
                    if (result.isCancelled()) source.cancel(true);
                });
                return result;
            }

            @Override public void cancel(SessionContext context, String id) { }
            @Override public void admitTravel(SessionContext context, String id) { }
        };
        return new HybridBusinessChatSpeechProvider(asr, business, chat, null, location);
    }
}
