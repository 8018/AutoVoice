package com.autovoice.server.app;

import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.CostLedger.*;
import com.autovoice.server.contracts.invite.ProviderPricing;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;

/** One registry for both legacy IDs and opaque, generation-specific gateway handles. */
final class TravelTasks implements AutoCloseable {
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(24), r -> {
        Thread thread = new Thread(r, "travel-guide");
        thread.setDaemon(true);
        return thread;
    }, new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledThreadPoolExecutor expiry;
    private final Map<Object, Task> tasks = new ConcurrentHashMap<>();
    private final Object lifecycle = new Object();
    private boolean closed;
    private final Consumer<Task> generate;
    private final Quote firstQuote;

    TravelTasks(ScheduledThreadPoolExecutor expiry, Quote firstQuote, Consumer<Task> generate) {
        this.expiry = expiry;
        expiry.setRemoveOnCancelPolicy(true);
        this.firstQuote = firstQuote;
        this.generate = generate;
    }

    void register(Task task, String utteranceId) {
        var sink = task.sink;
        var owner = OperationSink.authority(sink);
        if (owner != null) {
            // Only the short registration callback takes lifecycle. Never hold it
            // while entering the gateway, cancelling a call or delivering a frame.
            Guide guide = new Guide();
            if (!owner.prepareTravel(guide, () -> {
                synchronized (lifecycle) {
                    if (closed) guide.rejected = task;
                    else tasks.put(guide.id, task);
                }
            })) return;
            if (guide.rejected == null) expireIfUnclaimed(guide.id, task);
        } else {
            String id = key(task.context, utteranceId);
            Task previous;
            synchronized (lifecycle) {
                if (closed) return;
                previous = tasks.get(id);
                if (previous != null) previous.cancelled.set(true);
                tasks.put(id, task);
            }
            if (previous != null) previous.releaseResources();
            OperationSink.bind(sink, () -> cancelTask(id, task));
            expireIfUnclaimed(id, task);
        }
    }

    private void expireIfUnclaimed(Object id, Task task) {
        try {
            task.expiration = expiry.schedule(() -> {
                if (task.started.compareAndSet(false, true)) cancelTask(id, task);
            }, 120, TimeUnit.SECONDS);
            if (task.started.get() || task.cancelled.get()) task.clearExpiration();
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            cancelTask(id, task);
        }
    }

    int pendingExpirations() { return expiry.getQueue().size(); }
    int activeTasks() { return tasks.size(); }

    private final class Guide implements OperationSink.Travel {
        // A resumed session can have multiple generations of the same request.
        // Accepted guides retain only the opaque key, never the task or its sink.
        private final Object id = new Object();
        private volatile Task rejected;

        @Override public CompletableFuture<Void> admit() { return admit(() -> false); }
        @Override public CompletableFuture<Void> admit(BooleanSupplier nextAttempt) {
            return admit(AttemptTicket.FREE, quote -> {
                if (!nextAttempt.getAsBoolean()) throw new StageGate.Revoked();
                return AttemptTicket.FREE;
            });
        }
        @Override public Quote firstQuote() {
            return rejected == null ? firstQuote : ProviderPricing.TRAVEL;
        }
        @Override public CompletableFuture<Void> admit(AttemptTicket first, Function<AttemptTicket.Reservation, AttemptTicket> reserve) {
            Task busy = rejected;
            if (busy == null) return start(id, first, reserve);
            if (busy.started.compareAndSet(false, true)) busy.emit("error", "攻略服务繁忙，请稍后重试");
            return CompletableFuture.completedFuture(null);
        }
        @Override public void cancel() {
            Task busy = rejected;
            if (busy != null) busy.cancel();
            else cancelTask(id, null);
        }
    }

    // A bound callback must never cancel a newer generation at the same legacy key.
    // Null selects the current generation for explicit cancellation by key.
    private void cancelTask(Object id, Task expected) {
        Task task;
        synchronized (lifecycle) {
            task = tasks.get(id);
            if (task == null || (expected != null && expected != task)) return;
            task.cancelled.set(true);
            tasks.remove(id);
        }
        task.releaseResources();
    }

    void admit(SessionContext context, String utteranceId) {
        if (context != null) start(key(context, utteranceId), AttemptTicket.FREE, quote -> AttemptTicket.FREE);
    }

    private CompletableFuture<Void> start(Object id, AttemptTicket first, Function<AttemptTicket.Reservation, AttemptTicket> reserve) {
        Task task = tasks.get(id);
        if (task == null || !task.active()) return CompletableFuture.completedFuture(null);
        synchronized (lifecycle) {
            if (closed || tasks.get(id) != task || !task.started.compareAndSet(false, true)) {
                return CompletableFuture.completedFuture(null);
            }
        }
        task.clearExpiration();
        task.first = first;
        task.reserve = reserve;
        var job = new Generation(id, task);
        try {
            workers.execute(job);
        } catch (RuntimeException overloaded) {
            // The error is a live output until delivery returns, just like a model frame.
            try { task.emit("error", "攻略服务繁忙，请稍后重试"); }
            finally { job.finish(); }
        }
        return job.finished;
    }

    private final class Generation implements Runnable {
        private final Object id;
        private final Task task;
        private final CompletableFuture<Void> finished = new CompletableFuture<>();

        Generation(Object id, Task task) {
            this.id = id;
            this.task = task;
        }

        @Override public void run() {
            try { generate.accept(task); }
            finally { finish(); }
        }

        private void finish() {
            synchronized (lifecycle) {
                tasks.remove(id, task);
            }
            finished.complete(null);
        }
    }

    void cancel(SessionContext context, String utteranceId) {
        if (utteranceId == null || utteranceId.isBlank()) return;
        if (context != null) {
            cancelTask(key(context, utteranceId), null);
        } else {
            tasks.forEach((key, task) -> {
                if (key instanceof String legacy && legacy.endsWith("|" + utteranceId)) cancelTask(key, task);
            });
        }
    }

    private static String key(SessionContext context, String utteranceId) {
        return context.owner() + "|" + context.sessionId() + "|" + utteranceId;
    }

    @Override public void close() {
        Task[] pending;
        synchronized (lifecycle) {
            if (closed) return;
            closed = true;
            pending = tasks.values().toArray(Task[]::new);
            // Once the handle disappears, concurrent cancel() can no longer revoke it.
            // Publish revocation before detaching, without running cleanup under the lock.
            for (Task task : pending) task.cancelled.set(true);
            tasks.clear();
        }
        expiry.shutdownNow();
        for (Task task : pending) task.releaseResources();
        // Running jobs acknowledge exit in finally. Only queued jobs can be released here.
        for (Runnable queued : workers.shutdownNow()) {
            if (queued instanceof Generation job) job.finished.complete(null);
        }
    }

    static final class Task {
        final String city;
        final int days;
        final String question;
        final SessionContext context;
        final OnlineAudioSink sink;
        volatile ScheduledFuture<?> expiration;
        AttemptTicket first;
        Function<AttemptTicket.Reservation, AttemptTicket> reserve;
        final AtomicBoolean started = new AtomicBoolean();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicReference<Call> call = new AtomicReference<>();

        Task(String city, int days, String question, SessionContext context, OnlineAudioSink sink) {
            this.city = city;
            this.days = days;
            this.question = question;
            this.context = context;
            this.sink = sink;
        }

        boolean active() {
            // The gateway check can block. The final atomic read orders local
            // admission against cancel(), without taking a lock across sink I/O.
            return !cancelled.get() && OperationSink.active(sink) && !cancelled.get();
        }

        void emit(String operation, String text) {
            if (active()) sink.onDocument(operation, text);
        }

        Response execute(Call.Factory client, Request request) throws IOException {
            if (!active()) throw new IOException("travel task cancelled");
            Call current = client.newCall(request.newBuilder().tag(AtomicBoolean.class, new AtomicBoolean()).build());
            call.set(current);
            if (!active()) {
                current.cancel();
                throw new IOException("travel task cancelled");
            }
            return current.execute();
        }

        void clearExpiration() {
            var current = expiration;
            if (current != null) current.cancel(false);
        }

        void cancel() {
            cancelled.set(true);
            releaseResources();
        }

        private void releaseResources() {
            clearExpiration();
            Call active = call.get();
            if (active != null) active.cancel();
        }
    }
}
