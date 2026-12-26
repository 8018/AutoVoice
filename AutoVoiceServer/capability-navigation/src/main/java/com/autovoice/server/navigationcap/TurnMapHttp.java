package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.StageGate;
import okhttp3.OkHttpClient;

import java.util.Objects;

/** Each request carries its own gate, including HTTP follow-ups. */
final class TurnMapHttp {
    private TurnMapHttp() {}

    static java.io.Closeable register(StageGate gate, okhttp3.Call call) {
        var registration = gate.onCancel(call::cancel);
        return () -> {
            try { registration.close(); }
            catch (Exception error) { throw new java.io.IOException("map cancellation cleanup failed", error); }
        };
    }

    static final class Billing {
        final CostLedger.Quote quote;
        AttemptTicket ticket = AttemptTicket.FREE;

        Billing(CostLedger.Quote quote) { this.quote = quote; }
    }

    static OkHttpClient client(OkHttpClient base) {
        return base.newBuilder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor(chain -> {
                    // A 503 with Retry-After: 0 can still cause another exchange within one execute().
                    var request = chain.request();
                    var gate = Objects.requireNonNull(request.tag(StageGate.class));
                    var billing = request.tag(Billing.class);
                    if (billing != null) {
                        billing.ticket = gate.reserve(billing.quote);
                        return chain.proceed(request);
                    }
                    var ticket = gate.reserve(ProviderPricing.MAP);
                    var response = chain.proceed(request);
                    if (response.isSuccessful()) {
                        try { ticket.settle(ProviderPricing.fixed(ProviderPricing.MAP)); }
                        catch (RuntimeException failure) { response.close(); throw failure; }
                    }
                    return response;
                }).build();
    }
}
