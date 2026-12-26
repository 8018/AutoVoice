package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.AttemptTicket;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.CostLedger.*;

/** Local estimates in nano-CNY. Every outgoing attempt consumes one model unit. */
public final class ProviderPricing {
    private ProviderPricing() {}

    public static final int DEEP_SEEK_MAX_OUTPUT = 2048;
    public static final Quote NEWS = new Quote(Service.NEWS, 100_000_000L, 1);
    public static final Quote TRAVEL = new Quote(Service.TRAVEL, 100_000_000L, 1);
    public static final Quote ASR = new Quote(Service.XFYUN_ASR, 20_000_000, 1);
    public static final Quote MAP = new Quote(Service.AMAP, 3_000_000, 1);
    public static final Quote MCP = new Quote(Service.MCP, 50_000_000, 1);
    public static final Quote SEARCH = new Quote(Service.DEEPSEEK_SEARCH, 50_000_000, 1);

    public static Amount fixed(Quote quote) {
        return new Amount(quote.ceilingNanos(), 0, 0, 0, 0, 0, 1);
    }

    public static Amount speech(String text) {
        long chars = text == null ? 0 : text.codePointCount(0, text.length());
        return new Amount(chars * 100_000, 0, 0, 0, 0, chars, 1);
    }

    public static AttemptTicket reserveSpeech(StageGate gate, Amount amount) {
        return gate.reserve(new Quote(Service.SAMBERT, Math.max(1, amount.nanos()), 1));
    }

    // UTF-8 bytes of the entire JSON including tool schemas, plus template overhead.
    // 2 / 0.04 / 8 CNY per million uncached input / cached input / output tokens.
    public static Quote deepSeek(int bytes, int maxOutput) {
        if (bytes <= 0 || bytes > 256 * 1024 || maxOutput <= 0 || maxOutput > 4096)
            throw new IllegalArgumentException("model request exceeds local limit");
        return new Quote(Service.DEEPSEEK, (bytes + 1024L) * 2000 + maxOutput * 8000L, 1);
    }

    public static Quote deepSeekFor(Service service, int bytes) {
        var model = deepSeek(bytes, DEEP_SEEK_MAX_OUTPUT);
        return new Quote(service, model.ceilingNanos(), model.modelUnits());
    }

    /** Optional counters are absent only when the provider omitted the field. */
    public record Usage(int input, int output, Integer cacheHit, Integer cacheMiss, Integer total) {
        /** Missing fields are null. A present but malformed counter must never be treated as missing. */
        public static Usage read(java.util.function.Function<String, Integer> field) {
            Integer input = field.apply("prompt_tokens");
            Integer output = field.apply("completion_tokens");
            if (input == null || output == null) return null;
            return new Usage(input, output, field.apply("prompt_cache_hit_tokens"),
                    field.apply("prompt_cache_miss_tokens"), field.apply("total_tokens"));
        }
    }

    public static void settleDeepSeek(AttemptTicket ticket, Usage usage) {
        if (usage == null) return;
        int input = usage.input();
        int output = usage.output();
        int hit = usage.cacheHit() == null ? 0 : usage.cacheHit();
        if (input <= 0 || output < 0 || hit < 0 || hit > input
                || (usage.cacheMiss() != null && usage.cacheMiss() != input - hit)
                || (usage.total() != null && usage.total() != (long) input + output)) return;
        long nanos = (input - hit) * 2000L + hit * 40L + output * 8000L;
        ticket.settle(new Amount(nanos, input, output, 0, 0, 0, 1, hit));
    }
}
