import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.arbitration.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.gateway.SegmentPipeline;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.gateway.TurnRecognizer;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;

// ML-01 characterizes the baseline only. No production latency threshold.
public class PoolIT {
    private static final long origin = System.nanoTime();
    private static final Map<Thread, String> running = new ConcurrentHashMap<>();
    private static final Map<String, Long> submitted = new ConcurrentHashMap<>();
    private static final Map<String, Long> started = new ConcurrentHashMap<>();
    private static final Map<String, Long> finished = new ConcurrentHashMap<>();
    private static final Map<String, Long> released = new ConcurrentHashMap<>();

    private static long now() { return System.nanoTime() - origin; }

    // First observed reuse is an upper bound on worker release. The fifth
    // request can itself be the next task on one of the original four workers.
    private static void reuse() {
        String prior = running.remove(Thread.currentThread());
        if (prior != null) released.put(prior, now());
    }

    private static void observeExit(ThreadPoolExecutor pool) throws InterruptedException {
        var seen = new CountDownLatch(4);
        var unblock = new CountDownLatch(1);
        try {
            for (int i = 0; i < 4; i++) pool.execute(() -> {
                reuse();
                seen.countDown();
                try {
                    if (!unblock.await(8, TimeUnit.SECONDS)) throw new AssertionError("probe timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
            if (!seen.await(5, TimeUnit.SECONDS)) throw new AssertionError("workers did not drain");
        } finally {
            unblock.countDown();
        }
    }

    private static void observe(String output) throws Exception {
        var http = new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build();
        var clock = Executors.newScheduledThreadPool(2);
        var got4 = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        String body = Files.readString(Path.of("cloud/shared/fixtures/deepseek-llm-reply.json"));
        TelemetryRecorder recorder = (id,event) -> {
            if ("queue".equals(event.payload().get("phase"))) {
                reuse();
                started.put(id, now());
                running.put(Thread.currentThread(), id);
            }
        };
        try (var server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                public MockResponse dispatch(RecordedRequest req) throws InterruptedException {
                    got4.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(504);
                    return new MockResponse().setBody(body);
                }
            });
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
            String url = "http://127.0.0.1:" + server.getPort() + "/chat/completions";
            try (var llm = new DeepSeekLlmProvider(new com.autovoice.server.app.GatewayModelTransport(http), "local-test", url, recorder)) {
                var field = llm.getClass().getDeclaredField("executorService");
                field.setAccessible(true);
                var pool = (ThreadPoolExecutor) field.get(llm);
                var results = new ConcurrentHashMap<String, CompletableFuture<Reply>>();
                LlmProvider measured = new LlmProvider() {
                    public CompletableFuture<Reply> chat(String text, SessionContext ctx) {
                        throw new AssertionError("missing ID");
                    }
                    public CompletableFuture<Reply> chat(String text, SessionContext ctx, String id) {
                        submitted.put(id, now());
                        var future = llm.chat(text, ctx, id);
                        future.thenRun(() -> finished.put(id, now()));
                        results.put(id, future);
                        return future;
                    }
                };
                TurnRecognizer nlu = (turnId, s, turnContext) -> CompletableFuture.completedFuture(Optional.of(new NluHit(s,
                    Intent.of("1.0","climate","power_on",Map.of(),1.0,"rexuninlu",null))));
                List<String> reasons = new CopyOnWriteArrayList<>();
                DecisionSink sink = e -> reasons.add(e.reason());
                var speech = new ClassicOnlineSpeechProvider((pcm,c) -> "打开空调", measured);
                System.out.println("OBS provider=" + speech.getClass().getName() + " model=" + llm.getClass().getName());
                for (int n = 1; n <= 4; n++) {
                    var ctx = new SessionContext("ctx"+n,"zh-CN",Map.of());
                    var pipe = new SegmentPipeline(speech, new RaceArbiter(15000,clock,sink),nlu,sink,recorder);
                    var answer = pipe.handleSegment(new byte[640], ctx, "u"+n);
                    if (!answer.intent().intent().equals("power_on")) throw new AssertionError("NLU intent");
                }
                if (!got4.await(5, TimeUnit.SECONDS) || !reasons.equals(Collections.nCopies(4,"nlu_won")))
                    throw new AssertionError("expected four outstanding HTTP calls after NLU wins");
                var fifth = measured.chat("天气怎么样",new SessionContext("ctx5","zh-CN",Map.of()),"u5");
                int busy = pool.getActiveCount(), queued = pool.getQueue().size();
                System.out.printf("OBS wins=%s busy=%d queued=%d sent=%d fifthDone=%b%n",
                    reasons,busy,queued,server.getRequestCount(),fifth.isDone());
                if (busy != 4 || queued != 1 || server.getRequestCount()!=4 || fifth.isDone())
                    throw new AssertionError("baseline occupancy changed");
                release.countDown();
                observeExit(pool);
                var trace = new ArrayList<Map<String,Object>>();
                for (int n=1; n<=5; n++) {
                    String id = "u"+n;
                    if (!"text".equals(results.get(id).get(5,TimeUnit.SECONDS).kind()))
                        throw new AssertionError("unexpected reply");
                    long submit = submitted.get(id), start = started.get(id), exit = released.get(id);
                    if (submit > start || start > exit) throw new AssertionError("clock order");
                    System.out.printf("OBS %s submitNs=%d startNs=%d releasedByNs=%d%n",id,submit,start,exit);
                    for (String event : List.of("openText","acquire","terminal","release")) {
                        Map<String,Object> row = new HashMap<>(Map.of("event",event,"epoch",1,"order",n,
                            "turnHash",id,"segmentHash","s"+n,"requestHash","r"+n));
                        row.put("monoNs", switch (event) {
                            case "terminal" -> finished.get(id);
                            case "release" -> exit;
                            default -> submit;
                        });
                        if (event.equals("terminal")) row.put("reason","REPLY");
                        if (event.equals("acquire") || event.equals("release")) {
                            row.put("resource","model");
                            row.put("object",n);
                        }
                        trace.add(row);
                    }
                }
                trace.sort(Comparator.comparingLong(row -> (long)row.get("monoNs")));
                Files.writeString(Path.of(output+".trace.json"), new ObjectMapper().writeValueAsString(trace));
                if (server.getRequestCount()!=5) throw new AssertionError("unexpected HTTP count");
                System.out.println("OBS completed=5");
            } finally {
                release.countDown();
            }
        } finally {
            clock.shutdownNow();
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            observe(args[3]);
            System.out.println("PASS");
        } catch (AssertionError failure) {
            System.out.println("ASSERT " + failure.getMessage());
            throw failure;
        }
    }
}
