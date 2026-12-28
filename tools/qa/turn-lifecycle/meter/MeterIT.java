package com.autovoice.server.llm;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.TurnIndex;

import com.autovoice.server.arbitration.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechResult;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.gateway.SegmentPipeline;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.util.concurrent.TimeUnit.*;

public final class MeterIT implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final long ORIGIN = System.nanoTime();
    static final ThreadLocal<String> HTTP_ID = new ThreadLocal<>();
    static final ThreadLocal<Row> CURRENT = new ThreadLocal<>();
    static long now() { return System.nanoTime() - ORIGIN; }
    static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static final class Row {
        public int registered;
        public long arrival;
        public boolean outputAllowed;
        public long toolStarted, toolExited, interrupted, removed;
        public final List<String> diagnostics = new CopyOnWriteArrayList<>();
        final CountDownLatch decided = new CountDownLatch(1);
        final CountDownLatch lateLoss = new CountDownLatch(1);
        final CountDownLatch lateReply = new CountDownLatch(1);
        void record(String turn, CloudArbiterEvent e) {
            require(id.equals(turn), "cross-turn event");
            diagnostics.add(e.kind() + "/" + e.route() + "/" + (e.reason() == null ? "-" : e.reason().wire()));
            if (e.kind() == CloudArbiterEvent.Kind.WON) decided.countDown();
            if (e.reason() == CloudArbiterEvent.Reason.COMMAND_ALREADY_WON) lateLoss.countDown();
            if (e.kind() == CloudArbiterEvent.Kind.RECEIVED && e.route().equals("llm")) lateReply.countDown();
        }
        void verifyDiagnostics() throws InterruptedException {
            require(decided.await(5, SECONDS), "missing WON " + id);
            if (hit && !rejected) require(lateLoss.await(5, SECONDS), "missing late loss " + id);
            if (!rejected && !"online_failed".equals(reason)) require(lateReply.await(5, SECONDS), "missing model " + id);
            require(diagnostics.stream().filter(d -> d.startsWith("WON/")).count() == 1, "winners " + id);
        }
        public String future;
        public String id, reason, output, http, event;
        public boolean hit, warm;
        public volatile boolean rejected;
        final CountDownLatch classified = new CountDownLatch(1);
        public int delay;
        public long due, submitted, started, lost, cancelRequested, upstreamStopped,
                workerReleased, usedByConsumer, returned, modelDone;
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        final CountDownLatch arrived = new CountDownLatch(1);
        final CountDownLatch allow = new CountDownLatch(1);
        volatile CompletableFuture<Reply> model;

        Row(String id) { this.id = id; }
        void decision(DecisionEntry entry) {
            if (entry.reason().equals("nlu_won") || entry.reason().equals("safety_timeout")) lost = now();
            require(reason == null, "duplicate decision");
            reason = entry.reason();
        }
        void checkModelExit() throws Exception {
            require(classified.await(30, SECONDS), "no model outcome " + id);
            if (!rejected) {
                drained();
                return;
            }
            require(started == 0 && workerReleased == 0 && arrived.getCount() == 1
                    && upstreamStopped == 0 && http == null && modelDone >= submitted, "false rejection " + id);
        }

        void drained() throws Exception {
            require(released.await(30, SECONDS), "missing worker " + id);
            require(stopped.await(5, SECONDS), "missing HTTP exit");
            require(submitted > 0 && submitted <= started && started <= upstreamStopped
                    && started <= workerReleased && modelDone > 0, "incomplete " + id);
        }
    }

    static void releaseWorker() {
        Row row = CURRENT.get();
        CURRENT.remove();
        if (row != null) {
            row.workerReleased = now();
            row.released.countDown();
        }
    }

    final Map<String, Row> rows = new ConcurrentHashMap<>();
    final ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
    final MockWebServer server = new MockWebServer();
    final OkHttpClient client = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
            .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                    .header("X-Probe", HTTP_ID.get()).build()))
            .eventListenerFactory(call -> new okhttp3.EventListener() {
                final Row row = rows.get(HTTP_ID.get());
                @Override public void callEnd(Call c) { stop("end"); }
                @Override public void callFailed(Call c, IOException e) { stop("failed"); }
                void stop(String state) {
                    row.http = state;
                    row.upstreamStopped = now();
                    row.stopped.countDown();
                }
            }).build();
    final DeepSeekLlmProvider llm;
    final ClassicOnlineSpeechProvider classic;
    final HybridBusinessChatSpeechProvider hybrid;

    MeterIT() throws Exception { this(false); }

    MeterIT(boolean tool) throws Exception {
        String body = Files.readString(Path.of("shared/fixtures/deepseek-llm-reply.json"));
        server.setDispatcher(new Dispatcher() {
            public MockResponse dispatch(RecordedRequest req) throws InterruptedException {
                Row row = rows.get(req.getHeader("X-Probe"));
                row.arrived.countDown();
                if (tool) return new MockResponse().setBody("""
                        {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                        {"id":"call-1","type":"function","function":{"name":"t","arguments":"{}"}}]}}]}
                        """);
                if (row.delay == 0) require(row.allow.await(12, SECONDS), "HTTP barrier");
                return new MockResponse().setBody(body).setHeadersDelay(row.delay, MILLISECONDS);
            }
        });
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
        String url = "http://127.0.0.1:" + server.getPort() + "/chat/completions";
        com.autovoice.server.contracts.telemetry.TelemetryRecorder recorder = (id, entry) -> {
            if ("queue".equals(entry.payload().get("phase"))) {
                Row row = rows.get(id);
                row.started = now();
                CURRENT.set(row);
            }
        };
        llm = tool ? new DeepSeekLlmProvider(new com.autovoice.server.app.GatewayModelTransport(client), "local-test", url, recorder,
                () -> List.of(new FunctionTool("t","probe","{}",ToolExecutionTraits.INDEPENDENT_QUERY)),
                DeepSeekLlmProvider.DEFAULT_TOOL_LOOP_BUDGET_MS, this::query, null)
                : new DeepSeekLlmProvider(new com.autovoice.server.app.GatewayModelTransport(client), "local-test", url, recorder);
        LlmProvider measured = new LlmProvider() {
            public CompletableFuture<Reply> chat(String text, SessionContext ctx) {
                throw new AssertionError("missing ID");
            }
            @Override public CompletableFuture<Reply> chat(String text, SessionContext ctx, String id, StageGate gate) {
                Row row = rows.get(id);
                row.submitted = now();
                row.model = llm.chat(text, ctx, id, gate);
                row.model.whenComplete((v, e) -> {
                    row.modelDone = now();
                    // The provider intentionally strips executor causes at the async boundary.
                    row.rejected = e instanceof LlmException
                            && "deepseek llm executor overloaded".equals(e.getMessage());
                    row.classified.countDown();
                });
                return row.model;
            }
        };
        classic = new ClassicOnlineSpeechProvider((pcm,c) -> "打开空调", measured);
        hybrid = new HybridBusinessChatSpeechProvider((pcm,c) -> "打开空调",
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic);
    }

    public void close() throws Exception {
        rows.values().forEach(r -> r.allow.countDown());
        hybrid.close();
        llm.close();
        timers.shutdownNow();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
        server.close();
    }

    SegmentPipeline pipeline(Row row, OnlineSpeechProvider provider, long timeout) {
        return new SegmentPipeline(provider, new RaceArbiter(timeout, 450, timers, row::decision, row::record),
                (turnId, s, turnContext) -> CompletableFuture.completedFuture(row.hit ? Optional.of(new NluHit(s,
                        Intent.of("1.0","climate","power_on",Map.of(),1.0,"rexuninlu",null))) : Optional.empty()),
                row::decision, (id, entry) -> {});
    }

    void request(Row row, OnlineSpeechProvider backend) {
        row.arrival = now();
        var answer = pipeline(row, backend, 15000).handleSegment(new byte[640],
                new SessionContext(row.id, "zh-CN", Map.of()), row.id);
        row.returned = now();
        row.output = answer.intent() == null ? answer.text() : answer.intent().intent();
        if (!row.hit && "llm_reply".equals(row.reason)) row.usedByConsumer = row.returned;
    }

    void cell(Path dir, String backend, int rate, int hits, int repeat) throws Exception {
        var random = new Random(122015);
        var inputs = new ArrayList<Row>();
        for (int block = 0; block < rate * 36; block++) {
            var delays = new ArrayList<>(List.of(200,200,200,200,200,200,1000,1000,1000,4000));
            var flags = new ArrayList<Boolean>();
            for (int i = 0; i < 10; i++) flags.add(i * 10 < hits);
            Collections.shuffle(delays, random);
            Collections.shuffle(flags, random);
            for (int i = 0; i < 10; i++) {
                Row row = new Row("u" + inputs.size());
                row.delay = delays.get(i);
                row.hit = flags.get(i);
                row.warm = inputs.size() < rate * 60;
                rows.put(row.id, row);
                inputs.add(row);
            }
        }
        try (var senders = Executors.newVirtualThreadPerTaskExecutor()) {
            var answers = new ArrayList<Future<?>>();
            long start = now();
            for (int i = 0; i < inputs.size(); i++) {
                Row row = inputs.get(i);
                row.due = start + i * SECONDS.toNanos(1) / rate;
                NANOSECONDS.sleep(row.due - now());
                answers.add(senders.submit(() -> request(row, backend.equals("hybrid") ? hybrid : classic)));
            }
            for (var f : answers) f.get();
        }
        for (var row : inputs) {
            row.checkModelExit();
            row.verifyDiagnostics();
            if (!row.rejected) require("end".equals(row.http), "HTTP " + row.id);
            if (row.hit) require("nlu_won".equals(row.reason) && "power_on".equals(row.output), row.id);
            else if (row.rejected) require("online_failed".equals(row.reason)
                    && SegmentPipeline.FALLBACK_TEXT.equals(row.output), "rejection " + row.id);
            else require("llm_reply".equals(row.reason) && "上海明天多云，25到31度。".equals(row.output), row.id);
            row.output = row.hit ? "command" : row.rejected ? "fallback" : "fixture";
        }
        require(server.getRequestCount() == inputs.stream().filter(r -> !r.rejected).count(), "arrival count");
        JSON.writeValue(dir.resolve(backend + "-" + rate + "-" + hits + "-" + repeat + ".json").toFile(), inputs);
    }

    // A cancelled fifth future only counts as a queue removal if the real queue loses
    // its item while all four earlier calls are still blocked.
    void queued(Path dir) throws Exception {
        var field = llm.getClass().getDeclaredField("executorService");
        field.setAccessible(true);
        var pool = (ThreadPoolExecutor) field.get(llm);
        require(pool.getCorePoolSize() == 4 && pool.getMaximumPoolSize() == 4
                && pool.getQueue().remainingCapacity() == 32, "pool shape");
        for (int i = 1; i <= 5; i++) {
            Row row = new Row("queue-" + i);
            rows.put(row.id, row);
            var f = classic.process(new byte[640], new SessionContext(row.id,"zh-CN", Map.of()), row.id);
            if (i <= 4) {
                require(row.arrived.await(5, SECONDS), "missing blocker");
                continue;
            }
            require(pool.getActiveCount() == 4 && pool.getQueue().size() == 1, "queue");
            row.cancelRequested = now();
            f.cancel(true);
            require(pool.getQueue().isEmpty() && row.model.isCancelled(), "queue removal");
            row.removed = now();
        }
        for (var row : rows.values()) {
            if (row.removed > 0) continue;
            row.allow.countDown();
            row.drained();
            require("end".equals(row.http) && !row.model.isCompletedExceptionally(), "blocker");
            row.usedByConsumer = now();
            require("text".equals(row.model.join().kind()), "control");
        }
        require(server.getRequestCount() == 4 && rows.get("queue-5").started == 0, "unexpected start");
        JSON.writeValue(dir.resolve("queue.json").toFile(), new TreeMap<>(rows).values());
    }

    void saturation(Path dir) throws Exception {
        for (int i = 0; i < 37; i++) {
            Row row = new Row("load-" + i);
            rows.put(row.id, row);
            classic.process(new byte[640], new SessionContext(row.id,"zh-CN", Map.of()), row.id);
            if (i < 4) require(row.arrived.await(5, SECONDS), "missing blocker");
            if (i == 36) require(row.rejected, "expected executor rejection");
        }
        rows.values().forEach(row -> row.allow.countDown());
        for (Row row : rows.values()) {
            row.checkModelExit();
            if (!row.rejected) {
                require("end".equals(row.http) && "text".equals(row.model.join().kind()), "control");
                row.usedByConsumer = now();
            }
        }
        require(server.getRequestCount() == 36, "saturated HTTP count");
        JSON.writeValue(dir.resolve("saturation.json").toFile(), new TreeMap<>(rows).values());
    }

    void tool(Path dir) throws Exception {
        Row row = new Row("tool");
        rows.put(row.id, row);
        row.allow.countDown();
        var f = classic.process(new byte[640], new SessionContext(row.id,"zh-CN", Map.of()), row.id);
        require(toolEntered.await(5, SECONDS), "missing tool");
        row.cancelRequested = now();
        try {
            f.cancel(true);
            row.drained();
            require(row.toolExited == 0 && row.model.isCancelled(), "tool released prematurely");
        } finally {
            resumeTool.countDown();
        }
        require(toolDone.await(5, SECONDS) && row.toolExited >= row.workerReleased
                && server.getRequestCount() == 1, "tool exit");
        JSON.writeValue(dir.resolve("tool.json").toFile(), row);
    }

    final CountDownLatch toolEntered = new CountDownLatch(1);
    final CountDownLatch resumeTool = new CountDownLatch(1);
    final CountDownLatch toolDone = new CountDownLatch(1);

    String query(String name, String args) {
        Row row = rows.get("tool");
        row.toolStarted = now();
        toolEntered.countDown();
        // Isolated read deliberately remains in progress across interruption.
        long until = now() + SECONDS.toNanos(8);
        try {
            while (now() < until) {
                try {
                    if (resumeTool.await(until - now(), NANOSECONDS)) return "ok";
                } catch (InterruptedException ignored) {
                    row.interrupted = now();
                }
            }
            throw new AssertionError("tool barrier");
        } finally {
            row.toolExited = now();
            toolDone.countDown();
        }
    }

    int registrations() throws Exception {
        var field = hybrid.getClass().getDeclaredField("active");
        field.setAccessible(true);
        return ((TurnIndex<?>) field.get(hybrid)).size();
    }

    void event(Row row, boolean omni) throws Exception {
        OnlineSpeechProvider provider = omni ? hybrid : classic;
        var ctx = new SessionContext(row.id, "zh-CN", Map.of());
        var gate = new com.autovoice.server.gateway.Admission(ctx, row.id);
        var candidate = new CompletableFuture<CompletableFuture<OnlineSpeechResult>>();
        OnlineSpeechProvider probe = new OnlineSpeechProvider() {
            public String id() { return provider.id(); }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext c, String id) {
                throw new AssertionError("no ASR sink");
            }
            public CompletableFuture<OnlineSpeechResult> process(byte[] pcm, SessionContext c,
                    String id, OnlineAudioSink audio, OnlineAsrSink asr) {
                var result = provider.process(pcm,c,id,audio,asr);
                candidate.complete(result);
                return result;
            }
        };
        row.hit = row.event.equals("NLU") || row.event.equals("CONSUMER");
        boolean timeout = row.event.equals("TIMEOUT");
        var pipe = pipeline(row, probe, timeout ? 1000 : 15000);
        boolean revoke = Set.of("CANCELLED","SUPERSEDED","CONNECTION_CLOSED").contains(row.event);
        var stop = revoke ? gate.stop() : new CompletableFuture<>();
        try (var device = new meter.DeviceWin(row.id);
             var sender = Executors.newVirtualThreadPerTaskExecutor()) {
            var answer = sender.submit(() -> {
                var result = pipe.handleSegment(new byte[640], ctx, row.id, "s", gate,
                        OnlineAsrSink.NOOP, null, stop);
                row.returned = now();
                return result;
            });
            var result = candidate.get(5, SECONDS);
            require(row.arrived.await(5, SECONDS), "no HTTP");
            row.registered = registrations();
            require(row.registered == (omni ? 1 : 0), "index");
            require(!result.isDone() && row.workerReleased == 0, "early exit");
            CompletableFuture<String> consumer = null;
            switch (row.event) {
                case "CONSUMER" -> consumer = row.model.thenApply(reply -> {
                    row.usedByConsumer = now();
                    return reply.text();
                });
                case "DEVICE" -> {
                    device.win();
                    row.lost = now();
                }
                case "PROVIDER" -> {
                    row.cancelRequested = now();
                    provider.cancel(ctx, row.id);
                }
                case "RESULT" -> {
                    row.cancelRequested = now();
                    result.cancel(true);
                }
                case "STOP" -> {
                    row.lost = now();
                    stop.complete(null);
                }
                case "CANCELLED", "SUPERSEDED", "CONNECTION_CLOSED" -> {
                    row.lost = now();
                    row.cancelRequested = row.lost;
                    gate.revoke(row.event);
                }
                case "NLU", "TIMEOUT" -> {}
                default -> throw new AssertionError(row.event);
            }
            boolean abort = row.event.equals("RESULT") || omni && (revoke || row.event.equals("PROVIDER"));
            if (abort) {
                row.drained(); // server still holds the response
                require("failed".equals(row.http) && result.isCancelled() && row.model.isCancelled(), row.id);
            } else {
                require(row.upstreamStopped == 0 && !row.model.isDone(), row.id);
            }
            boolean detached = revoke || row.event.equals("STOP");
            if (detached || timeout || row.hit) {
                var early = answer.get(5, SECONDS);
                if (detached) require(early == null, "leaked output");
                else if (timeout) require(SegmentPipeline.FALLBACK_TEXT.equals(early.text()), "timeout");
                else require(early.intent().intent().equals("power_on"), "NLU");
            }
            row.allow.countDown();
            row.drained();
            if (!abort) require("end".equals(row.http) && !row.model.isCompletedExceptionally(), row.id);
            var reply = answer.get(5, SECONDS);
            if (consumer != null) require("上海明天多云，25到31度。".equals(consumer.get(5, SECONDS)), "consumer");
            if (row.event.equals("DEVICE")) device.late(reply.text());
            row.output = detached ? "none" : row.hit ? "command" : abort || timeout ? "fallback"
                    : row.event.equals("DEVICE") ? "local" : "fixture";
            if (!detached && !row.hit) {
                String expected = abort || timeout ? SegmentPipeline.FALLBACK_TEXT : "上海明天多云，25到31度。";
                require(expected.equals(reply.text()), "output " + row.id);
            }
            String reason = row.hit ? "nlu_won" : timeout ? "safety_timeout" : abort || revoke
                    ? "online_failed" : "llm_reply";
            row.verifyDiagnostics();
            require(reason.equals(row.reason), row.id + " decision " + row.reason);
            row.future = result.isCancelled() ? "cancelled" : result.isCompletedExceptionally() ? "failed" : "ok";
            row.outputAllowed = gate.cancellationRegistrar().active();
            require(registrations() == 0 && row.outputAllowed != revoke, "ownership");
            require(row.future.equals(abort || revoke ? "cancelled" : "ok"), "result " + row.id);
            if (row.output.equals("fixture")) row.usedByConsumer = row.returned;
        } finally {
            row.allow.countDown();
        }
    }

    void events(Path dir) throws Exception {
        for (boolean omni : List.of(false,true)) {
            for (String event : List.of("PROVIDER","RESULT","STOP","NLU","DEVICE","TIMEOUT",
                    "CANCELLED","SUPERSEDED","CONNECTION_CLOSED","CONSUMER")) {
                Row row = new Row((omni ? "hybrid-" : "classic-") + event);
                row.event = event;
                rows.put(row.id, row);
                event(row, omni);
                System.out.println(JSON.writeValueAsString(row));
            }
        }
        require(server.getRequestCount() == rows.size(), "HTTP balance");
        JSON.writeValue(dir.resolve("events.json").toFile(), new TreeMap<>(rows).values());
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        if ("events".equals(args[1])) {
            try (var meter = new MeterIT()) { meter.events(dir); }
            try (var meter = new MeterIT()) { meter.queued(dir); }
            try (var meter = new MeterIT()) { meter.saturation(dir); }
            try (var meter = new MeterIT(true)) { meter.tool(dir); }
            return;
        }
        try (var jobs = Executors.newCachedThreadPool()) {
            var runs = new ArrayList<Future<Void>>();
            for (int rate : List.of(1,3,5)) for (int hits : List.of(0,50,90)) for (int repeat : List.of(1,2,3))
                runs.add(jobs.submit(() -> {
                    try (var meter = new MeterIT()) { meter.cell(dir, args[1], rate, hits, repeat); }
                    return null;
                }));
            for (var run : runs) run.get();
        }
    }
}
