package com.autovoice.server.contracts.cost;

import com.autovoice.server.contracts.AttemptTicket;
import java.util.List;
import java.util.Objects;

/** Invitation spend, in billionths of CNY. All token counters are disjoint (text vs audio). */
public interface CostLedger {
    long YUAN = 1_000_000_000L;
    enum Service { DEEPSEEK, XFYUN_ASR, SAMBERT, AMAP, MCP, NEWS, TRAVEL, QWEN_OMNI,
        CHAT_OPEN, CHAT_RENEW, CHAT_EXTRA, CHAT_ASR, DEEPSEEK_SEARCH, TRAVEL_SEARCH, OTHER }

    record Quote(Service service, long ceilingNanos, int modelUnits) implements AttemptTicket.Reservation {
        public Quote {
            Objects.requireNonNull(service);
            if (ceilingNanos <= 0 || modelUnits < 0 || modelUnits > 1)
                throw new IllegalArgumentException("Invalid reservation");
        }
    }
    record Amount(long nanos, long inputTokens, long outputTokens, long audioIn, long audioOut,
                  long chars, long calls, long cachedInputTokens) implements AttemptTicket.Receipt {
        public Amount(long nanos, long inputTokens, long outputTokens, long audioIn, long audioOut,
                      long chars, long calls) {
            this(nanos, inputTokens, outputTokens, audioIn, audioOut, chars, calls, 0);
        }
        public Amount {
            if ((nanos | inputTokens | outputTokens | audioIn | audioOut | chars | calls | cachedInputTokens) < 0
                    || cachedInputTokens > inputTokens)
                throw new IllegalArgumentException("Negative amount or usage");
        }
    }
    record Totals(long settledNanos, long heldNanos, long attempts, long inputTokens, long outputTokens,
                  long audioIn, long audioOut, long chars, long calls, long cachedInputTokens) {
        public Totals(long settledNanos, long heldNanos, long attempts, long inputTokens, long outputTokens,
                      long audioIn, long audioOut, long chars, long calls) {
            this(settledNanos, heldNanos, attempts, inputTokens, outputTokens, audioIn, audioOut, chars, calls, 0);
        }
    }
    record Row(String key, Totals today, Totals cumulative) {}
    record Invoice(String date, Service service, long nanos, Long estimatedNanos) {
        public Invoice(String date, Service service, long nanos) { this(date, service, nanos, null); }
    }
    record Summary(String date, long cycle, long dailyLimitNanos, long totalLimitNanos, Totals today,
                   Totals cumulative, int level, boolean blocked, List<Row> services, List<Row> members,
                   List<Invoice> invoices, List<String> alerts) {
        public Summary {
            services = services == null ? List.of() : List.copyOf(services);
            members = members == null ? List.of() : List.copyOf(members);
            invoices = invoices == null ? List.of() : List.copyOf(invoices);
            alerts = alerts == null ? List.of() : List.copyOf(alerts);
        }
    }

    /** Unavailable implementations must not admit traffic. */
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
    default boolean reserve(DeviceIdentity id, String attemptId, Quote quote) { throw new UnsupportedOperationException(); }
    default void settle(String attemptId, Amount amount) { throw new UnsupportedOperationException(); }
    default Summary costs() { throw new UnsupportedOperationException(); }
    default boolean resetCosts(long expectedCycle) { throw new UnsupportedOperationException(); }
    default void invoice(Invoice invoice) { throw new UnsupportedOperationException(); }
}
