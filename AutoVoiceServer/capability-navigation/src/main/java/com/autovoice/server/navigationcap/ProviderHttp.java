package com.autovoice.server.navigationcap;

import okhttp3.OkHttpClient;

/** Share the dispatcher and connections across this adapter family without exporting the SDK. */
final class ProviderHttp {
    static final OkHttpClient CLIENT = new OkHttpClient();
    private ProviderHttp() {}
}
