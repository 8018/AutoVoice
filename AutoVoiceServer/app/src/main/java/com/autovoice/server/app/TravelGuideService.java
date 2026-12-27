package com.autovoice.server.app;

import com.autovoice.server.app.TravelTasks.Task;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.businesscatalog.TravelPlan;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.cost.CostLedger.Service;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.safety.ContentSafety;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Search-grounded Markdown guide, launched only after the client accepts the travel action. */
final class TravelGuideService implements TravelGuideProvider, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TravelGuideService.class);
    private final TravelTasks tasks;
    private final TravelSearch search;
    private final GuideStream model;

    TravelGuideService(OkHttpClient client, String searchKey, String llmKey,
                       String searchEndpoint, String llmEndpoint) {
        this(client, searchKey, "", "", llmKey, searchEndpoint, llmEndpoint);
    }

    TravelGuideService(OkHttpClient client, String searchKey, String secretId, String secretKey,
                       String llmKey, String searchEndpoint, String llmEndpoint) {
        this(client, searchKey, secretId, secretKey, llmKey, searchEndpoint, llmEndpoint,
                Clock.systemUTC(), new ScheduledThreadPoolExecutor(
                        1, Thread.ofPlatform().daemon().name("travel-expiry").factory()));
    }

    TravelGuideService(OkHttpClient client, String searchKey, String secretId, String secretKey,
                       String llmKey, String searchEndpoint, String llmEndpoint,
                       Clock clock, ScheduledThreadPoolExecutor expiry) {
        var http = client.newBuilder().callTimeout(Duration.ofSeconds(50))
                .retryOnConnectionFailure(false).followRedirects(false)
                .addNetworkInterceptor(chain -> {
                    // OkHttp may otherwise replay a prepaid POST on 503 with Retry-After: 0.
                    var sent = chain.call().request().tag(AtomicBoolean.class);
                    if (sent == null || sent.getAndSet(true)) throw new IOException("travel replay blocked");
                    return chain.proceed(chain.request());
                }).build();
        search = new TravelSearch(http, clock, searchKey, secretId, secretKey, searchEndpoint);
        model = new GuideStream(http, llmKey, llmEndpoint);
        var first = search.configured() ? TravelSearch.SEARCH : ProviderPricing.deepSeekFor(Service.TRAVEL, 256 * 1024);
        tasks = new TravelTasks(expiry, first, this::generate);
    }

    @Override public Reply prepare(Reply reply, String text, SessionContext context,
                                   String utteranceId, OnlineAudioSink sink) {
        Intent intent = reply == null ? null : reply.intent();
        var plan = TravelPlan.fromIntent(intent);
        if (plan.isEmpty() || context == null) return reply;
        Task task = new Task(plan.get().city(), plan.get().days(), text, context,
                sink == null ? OnlineAudioSink.NOOP : sink);
        tasks.register(task, utteranceId);
        return reply;
    }

    int pendingExpirations() { return tasks.pendingExpirations(); }
    int activeTasks() { return tasks.activeTasks(); }

    @Override public void admit(SessionContext context, String utteranceId) {
        tasks.admit(context, utteranceId);
    }

    @Override public void cancel(SessionContext context, String utteranceId) {
        tasks.cancel(context, utteranceId);
    }

    @Override public void close() { tasks.close(); }

    private void generate(Task task) {
        if (!task.active()) return;
        task.emit("start", "");
        try {
            if (!model.configured()) {
                throw new IOException("travel LLM API key is not configured");
            }
            String sources = search.fetchSourcesOrFallback(task);
            if (!task.active()) return;
            if (ContentSafety.blocked("travel-source", sources)) {
                task.emit("error", ContentSafety.REFUSAL);
                return;
            }
            model.streamGuide(task, sources, search.configured());
        } catch (Exception error) {
            if (task.active()) {
                LOG.warn("travel guide generation failed");
                task.emit("error", "攻略生成失败，请稍后重试");
            }
        }
    }
}
