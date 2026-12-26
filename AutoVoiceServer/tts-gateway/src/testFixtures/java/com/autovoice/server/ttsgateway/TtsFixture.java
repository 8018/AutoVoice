package com.autovoice.server.ttsgateway;

import okhttp3.OkHttpClient;

/** Keep the test dispatcher and event listener observable during the joint drain test. */
public final class TtsFixture {
    private TtsFixture() {}
    public static RemoteTtsProvider remote(OkHttpClient client, String url) {
        return new RemoteTtsProvider(client, url);
    }
}
