package com.autovoice.server.app;

import com.autovoice.server.llm.ModelTransport;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Preserve the gateway's connection pool, offline interceptor and trace hooks. */
public final class GatewayModelTransport implements ModelTransport {
    private final OkHttpClient client;

    public GatewayModelTransport(OkHttpClient client) {
        this.client = client.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor(chain -> {
                    // Retry-After: 0 on a 503 must never replay a prepaid POST.
                    var sent = chain.call().request().tag(AtomicBoolean.class);
                    if (sent == null || sent.getAndSet(true)) throw new IOException("paid replay blocked");
                    return chain.proceed(chain.request());
                }).build();
    }

    public Call newCall(String endpoint, String authorization, byte[] json, long timeoutMs) {
        var request = new Request.Builder().tag(AtomicBoolean.class, new AtomicBoolean()).url(endpoint)
                .post(RequestBody.create(json, MediaType.get("application/json; charset=utf-8")))
                .header("Authorization", authorization).build();
        var call = client.newCall(request);
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
        return new Call() {
            public void cancel() { call.cancel(); }
            public boolean isCanceled() { return call.isCanceled(); }
            public Response execute() throws IOException {
                var response = call.execute();
                if (response.body() == null) {
                    response.close();
                    throw new IOException("missing response body");
                }
                return new Result(response.code(), response.body().charStream());
            }
        };
    }
}
