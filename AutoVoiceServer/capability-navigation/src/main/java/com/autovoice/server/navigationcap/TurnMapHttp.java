package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import okhttp3.OkHttpClient;

import java.util.Objects;

/** Only for turn-scoped map requests. Each request carries its own gate, including HTTP follow-ups. */
final class TurnMapHttp {
    private TurnMapHttp() {}

    static OkHttpClient client(OkHttpClient base) {
        return base.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor(chain -> {
                    // A 503 with Retry-After: 0 can still cause another exchange within one execute().
                    var request = chain.request();
                    Objects.requireNonNull(request.tag(StageGate.class)).start();
                    return chain.proceed(request);
                }).build();
    }
}
