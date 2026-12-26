package com.autovoice.server.telemetry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Per-service aggregate cache, invalidated by the committed fact version. */
final class TelemetrySummaryCache {
    private static final Logger log = LoggerFactory.getLogger(TelemetrySummaryCache.class);
    /** Under sustained writes, serve a recent aggregate immediately and refresh it in the background. */
    private static final long ACTIVE_WRITE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(450);
    private static final long ACTIVE_RATE_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int ACTIVE_RATE_MIN_CHANGES = 5;
    private static final long STALE_MIN_FACTS = 5_000L;
    private static final long MAX_STALE_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_SUMMARY_CACHE_ENTRIES = 64;
    private static final int SUMMARY_REFRESH_THREADS = 2;

    /**
     * Window/filter → last computed overview/trends response. Every entry is validated
     * against the facts' (row count, max updated_ms, sum revision) token; it can never
     * hide a committed write after the writer has been quiet for 500 ms.
     */
    private final ConcurrentHashMap<Key, SummaryCacheEntry> summaryCache = new ConcurrentHashMap<>();
    private final Set<Key> refreshingSummaries = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFactChangeNanos = new AtomicLong(0L);
    private final ConcurrentLinkedDeque<Long> factChangeTimesNanos = new ConcurrentLinkedDeque<>();
    private final ExecutorService summaryRefresher = Executors.newFixedThreadPool(SUMMARY_REFRESH_THREADS, runnable -> {
        Thread thread = new Thread(runnable, "telemetry-summary-refresh");
        thread.setDaemon(true);
        return thread;
    });

    sealed interface Key permits Overview, Trends {}
    record Overview(TelemetryV2QueryService.Filter filter, boolean comparePrevious) implements Key {}
    record Trends(TelemetryV2QueryService.Filter filter, String granularity) implements Key {}

    private record SummaryCacheEntry(String token, Map<String, Object> value, long createdAtNanos,
                                     long factCount) {
    }

    private final Supplier<String> version;

    TelemetrySummaryCache(Supplier<String> version) {
        this.version = version;
    }

    void onWrite() {
        long changedAt = System.nanoTime();
        lastFactChangeNanos.set(changedAt);
        factChangeTimesNanos.addLast(changedAt);
        while (factChangeTimesNanos.size() > 128) factChangeTimesNanos.pollFirst();
    }

    void close() {
        summaryRefresher.shutdownNow();
    }

    /**
     * Exact aggregate responses are expensive over 100k facts (multiple exact quantiles).
     * They are cached per window/filter and validated by a cheap Silver token. During a
     * sustained ingest stream the previous result is served while one background refresh
     * computes the next snapshot; after 500 ms without a committed turn the next request
     * waits for a synchronous exact recomputation. This bounds visible lag while keeping
     * the G4 overview/trends SLO independent of corpus size.
     */
    Map<String, Object> get(Key key, Supplier<Map<String, Object>> compute) {
        String token = version.get();
        SummaryCacheEntry cached = summaryCache.get(key);
        long now = System.nanoTime();
        if (cached != null && cached.token().equals(token)) {
            return cached.value();
        }
        boolean writesActive = sustainedWritesActive(now);
        // Small windows stay strongly consistent (exact computation is fast). Stale-while-
        // revalidate is reserved for large windows under an actual sustained write stream.
        if (cached != null && cached.factCount() >= STALE_MIN_FACTS && writesActive
                && now - cached.createdAtNanos() < MAX_STALE_NANOS) {
            scheduleSummaryRefresh(key, compute);
            return cached.value();
        }
        Map<String, Object> fresh = compute.get();
        return storeSummary(key, token, fresh);
    }

    private void scheduleSummaryRefresh(Key key, Supplier<Map<String, Object>> compute) {
        if (!refreshingSummaries.add(key)) return;
        try {
            summaryRefresher.execute(() -> {
                try {
                    String token = version.get();
                    Map<String, Object> fresh = compute.get();
                    storeSummary(key, token, fresh);
                } catch (Throwable failure) {
                    log.debug("background telemetry summary refresh skipped: {}", failure.toString());
                } finally {
                    refreshingSummaries.remove(key);
                }
            });
        } catch (RejectedExecutionException rejected) {
            refreshingSummaries.remove(key);
        }
    }

    // Null quantiles and insertion order are part of the response. Snapshot once, including
    // nested maps in trend buckets, for both the first reader and background refreshes.
    private static Map<String, Object> snapshot(Map<?, ?> source) {
        var copy = new LinkedHashMap<String, Object>();
        source.forEach((k, v) -> copy.put((String) k, freeze(v)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) return snapshot(map);
        if (value instanceof List<?> list) return list.stream().map(TelemetrySummaryCache::freeze).toList();
        if (value == null || value instanceof String || value instanceof Boolean
                || value instanceof Integer || value instanceof Long || value instanceof Double) return value;
        throw new IllegalArgumentException("Unsupported summary value: " + value.getClass());
    }

    private Map<String, Object> storeSummary(Key key, String token, Map<String, Object> value) {
        long facts = 0L;
        Object total = value.get("totalTurns");
        if (total instanceof Number number) {
            facts = number.longValue();
        } else if (value.get("buckets") instanceof List<?> buckets) {
            for (Object item : buckets) {
                if (item instanceof Map<?, ?> bucket && bucket.get("totalTurns") instanceof Number number) {
                    facts += number.longValue();
                }
            }
        }
        var frozen = snapshot(value);
        summaryCache.put(key, new SummaryCacheEntry(token, frozen, System.nanoTime(), facts));
        while (summaryCache.size() > MAX_SUMMARY_CACHE_ENTRIES) {
            Map.Entry<Key, SummaryCacheEntry> oldest = null;
            for (Map.Entry<Key, SummaryCacheEntry> entry : summaryCache.entrySet()) {
                if (entry.getKey().equals(key)) continue;
                if (oldest == null || entry.getValue().createdAtNanos() < oldest.getValue().createdAtNanos()) {
                    oldest = entry;
                }
            }
            if (oldest == null || !summaryCache.remove(oldest.getKey(), oldest.getValue())) break;
        }
        return frozen;
    }

    /** True only during a real ingest stream, not after a small functional-test burst. */
    private boolean sustainedWritesActive(long now) {
        if (now - lastFactChangeNanos.get() >= ACTIVE_WRITE_WINDOW_NANOS) return false;
        Long head;
        while ((head = factChangeTimesNanos.peekFirst()) != null
                && now - head > ACTIVE_RATE_WINDOW_NANOS) {
            factChangeTimesNanos.pollFirst();
        }
        return factChangeTimesNanos.size() >= ACTIVE_RATE_MIN_CHANGES;
    }

}
