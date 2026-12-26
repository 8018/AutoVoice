package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.NewsSlot;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.AttemptTicket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class NewsStreamEndpoint implements NewsSlot {
    private final TurnOutputPermit permit;
    private final Consumer<Map<String,Object>> send;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile Generation task;
    private AttemptTicket ticket = AttemptTicket.FREE;

    private volatile Runnable cancel;
    private volatile boolean armed;
    private int seq;

    NewsStreamEndpoint(TurnOutputPermit permit, Consumer<Map<String,Object>> send) {
        this.permit = permit;
        this.send = send;
    }

    @Override public synchronized boolean prepare(Generation task, Runnable cancel) {
        if (this.task != null || !permit.allowsOutput()) return false;
        this.task = task;
        this.cancel = cancel;
        return true;
    }

    void reserve(java.util.function.Function<AttemptTicket.Reservation, AttemptTicket> reserve) {
        var quote = task.quote();
        ticket = reserve.apply(quote == null ? ProviderPricing.NEWS : quote);
    }

    boolean active() { return armed && permit.allowsOutput(); }

    boolean arm() {
        return armed = task != null && permit.allowsOutput();
    }

    void stop() {
        armed = false;
        var action = cancel;
        if (action != null) action.run();
    }

    boolean start(String id, String segment, Executor executor) {
        if (!armed || !permit.utteranceId().equals(id) || segment == null || !segment.equals(permit.segmentId())
                || !permit.allowsOutput() || !started.compareAndSet(false,true)) return false;
        emit("start","");
        try {
            executor.execute(this::run);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            emit("error","新闻服务繁忙");
            stop();
        }
        return true;
    }

    private void run() {
        if (!armed || !permit.allowsOutput()) return;
        var full = new StringBuilder();
        var gate = new TravelDocumentInterceptor(() -> armed && permit.allowsOutput(), (operation, text) -> {
            if ("delta".equals(operation)) emit(operation, text);
            if ("error".equals(operation)) {
                try { emit(operation, text); } finally { stop(); }
            }
        });
        gate.accept("start", "");
        try {
            task.run(text -> {
                if (!armed || !permit.allowsOutput() || text.length() > 4096 - full.length())
                    throw new IllegalStateException("invalid news stream");
                full.append(text);
                if (!gate.accept("delta",text) || !armed) throw new IllegalStateException("news stopped");
            }, ticket);
            if (full.toString().isBlank()) throw new IllegalStateException("empty news");
        } catch (Exception e) {
            emit("error","新闻未完整生成");
            return;
        }
        if (gate.accept("complete","") && armed) emit("complete",full.toString());
    }

    private void emit(String operation,String text) {
        var payload = new LinkedHashMap<String,Object>();
        payload.put("segmentId",permit.segmentId());
        payload.put("utteranceId",permit.utteranceId());
        payload.put("seq",seq++);
        payload.put("operation",operation);
        payload.put("text",text);
        if ("complete".equals(operation)) payload.put("speakText",MarkdownSpeech.plain(text));
        permit.admit(() -> { if (armed) send.accept(payload); });
    }
}
