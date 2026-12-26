package com.autovoice.server.safety;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import java.io.IOException;
import java.util.concurrent.*;

/** Single writer for each gateway or TTS process. HTTP runs only on startup and the poller. */
public final class SafetySync implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(SafetySync.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final OkHttpClient client;
    private final Request request;
    private final ScheduledExecutorService executor;
    private SafetyPolicy active;
    private boolean closed;

    public SafetySync(String url, String token, long pollMs) {
        if (url == null || url.isBlank()) {
            client = null;
            request = null;
            executor = null;
            return;
        }
        if (token == null || token.isBlank() || pollMs < 1000 || pollMs > 600_000)
            throw new IllegalArgumentException("content safety requires a service token and 1–600 s polling");
        request = new Request.Builder().url(url.strip().replaceFirst("/+$", "") + "/api/config/content-safety")
                .header("X-Skill-Service-Token", token).build();
        client = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .callTimeout(3, TimeUnit.SECONDS).retryOnConnectionFailure(false).build();
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .daemon().name("safety-refresh").factory());
        ContentSafety.install(null);
        refresh();
        executor.scheduleWithFixedDelay(this::refresh, pollMs, pollMs, TimeUnit.MILLISECONDS);
    }

    synchronized boolean refresh() {
        if (closed || request == null) return false;
        try (var response = client.newCall(request).execute()) {
            var body = response.body();
            if (response.code() != 200 || body == null || body.source().request(MAX_BYTES + 1L))
                throw new IOException();
            var next = SafetyPolicy.fromTree(JSON.readTree(body.bytes()));
            if (next.equals(active)) return true;
            if ((active != null && next.version() <= active.version())
                    || (next.version() == 0 && !next.equals(SafetyPolicy.defaults())))
                throw new IllegalArgumentException("inconsistent version");
            var snapshot = new SafetyEngine(next);
            ContentSafety.install(snapshot);
            active = next;
            LOG.log(System.Logger.Level.INFO, "content_policy_loaded version={0} terms={1} mode={2}",
                    next.version(), next.words().size(), next.semanticMode());
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "content_policy_refresh_failed retained={0}",
                    active == null ? "unavailable" : active.version());
            return false;
        }
    }

    @Override public synchronized void close() {
        if (closed || executor == null) return;
        closed = true;
        executor.shutdownNow();
        client.connectionPool().evictAll();
        ContentSafety.reset();
    }
}
