package com.autovoice.server.llm;

import okhttp3.*;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

record TestModelTransport(OkHttpClient http) implements ModelTransport {
    public Call newCall(String url, String authorization, byte[] json, long timeoutMs) {
        var call = http.newCall(new Request.Builder().url(url).header("Authorization", authorization)
                .post(RequestBody.create(json, MediaType.get("application/json; charset=utf-8"))).build());
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
        return wrap(call);
    }

    static Call wrap(okhttp3.Call call) {
        return new Call() {
            public boolean isCanceled() { return call.isCanceled(); }
            public void cancel() { call.cancel(); }
            public Response execute() throws IOException {
                var response = call.execute();
                return new Result(response.code(), response.body().charStream());
            }
        };
    }
}
