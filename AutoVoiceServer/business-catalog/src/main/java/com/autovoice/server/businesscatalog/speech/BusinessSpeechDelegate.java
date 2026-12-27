package com.autovoice.server.businesscatalog.speech;

import com.autovoice.server.contracts.SessionContext;

import java.util.concurrent.CompletableFuture;

/** Business continuation after routing. Input from explicit text carries an empty ASR transcript. */
public interface BusinessSpeechDelegate {
    CompletableFuture<OnlineSpeechResult> completeBusinessText(
            String text, SessionContext context, String utteranceId, String asrText, OnlineAudioSink sink);

    void cancel(SessionContext context, String utteranceId);

    void admitTravel(SessionContext context, String utteranceId);
}
