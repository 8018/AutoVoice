package com.autovoice.server.skillmanager;

import com.autovoice.server.llm.ModelTransport;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.*;

final class StudioModelTransport implements ModelTransport {
    private final OkHttpClient client;

    StudioModelTransport(OkHttpClient traced) {
        client = traced.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor(chain -> {
                    if (chain.request().tag(AtomicBoolean.class).getAndSet(true))
                        throw new IOException("studio replay blocked");
                    return chain.proceed(chain.request());
                }).build();
    }

    public Call newCall(String endpoint, String authorization, byte[] json, long timeoutMs) {
        var call = client.newCall(new Request.Builder().url(endpoint)
                .tag(AtomicBoolean.class, new AtomicBoolean()).header("Authorization", authorization)
                .post(RequestBody.create(json, MediaType.get("application/json; charset=utf-8"))).build());
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
        return new Call() {
            public boolean isCanceled() { return call.isCanceled(); }
            public void cancel() { call.cancel(); }
            public Response execute() throws IOException {
                var response = call.execute();
                if (response.body() == null) {
                    response.close();
                    throw new IOException("empty studio response");
                }
                return new Result(response.code(), response.body().charStream());
            }
        };
    }
}
