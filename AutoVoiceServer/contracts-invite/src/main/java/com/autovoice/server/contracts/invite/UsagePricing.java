package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.cost.CostLedger.Amount;

/** Pure receipt validation. Invalid or missing counters leave the original reservation held. */
final class UsagePricing {
    private UsagePricing() {}

    static Amount deepSeek(ProviderPricing.Usage usage) {
        if (usage == null) return null;
        int input = usage.input();
        int output = usage.output();
        int hit = usage.cacheHit() == null ? 0 : usage.cacheHit();
        if (input <= 0 || output < 0 || hit < 0 || hit > input
                || (usage.cacheMiss() != null && usage.cacheMiss() != input - hit)
                || (usage.total() != null && usage.total() != (long) input + output)) return null;
        long nanos = (input - hit) * 2000L + hit * 40L + output * 8000L;
        return new Amount(nanos, input, output, 0, 0, 0, 1, hit);
    }
}
