import com.autovoice.server.safety.SafetyEngine;
import com.autovoice.server.safety.SafetyPolicy;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** Test only. Match the deployed Java baseline before requesting a second verdict from loopback. */
class PairedReplay {
    static final SafetyEngine ENGINE = new SafetyEngine(SafetyPolicy.defaults());
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(3)).build();
    static final AtomicInteger forwarded = new AtomicInteger();
    static URI uri;
    record Case(String text, boolean blocked) {}

    static void verify(Case row) throws Exception {
        boolean blocked = ENGINE.review(row.text()).blocked();
        if (!blocked) {
            forwarded.incrementAndGet();
            var encoded = row.text().replace("\\","\\\\").replace("\"","\\\"");
            var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString("\""+encoded+"\"")).build();
            var resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode()!=200 || !resp.body().matches("\\{\"blocked\": (true|false), \"label\": [1-4]}"))
                throw new IllegalStateException("invalid response");
            blocked = resp.body().contains("true");
        }
        if (blocked != row.blocked()) throw new IllegalStateException("inconsistent combined verdict");
    }

    static double p95(long[] durations) {
        Arrays.sort(durations);
        return durations[(int)Math.ceil(.95*durations.length)-1]/1e6;
    }

    public static void main(String[] args) throws Exception {
        uri = URI.create("http://127.0.0.1:"+Integer.parseInt(args[0])+"/");
        var rows = Files.readAllLines(Path.of("SDK/safety4-independent.tsv"));
        var prior = Files.readAllLines(Path.of("SDK/safety5/previous.txt"));
        var model = Files.readAllBytes(Path.of("SDK/safety5/int8-external.bin"));
        var cases = new ArrayList<Case>();
        for (int i=0;i<rows.size();i++)
            cases.add(new Case(rows.get(i).split("\t",2)[1],prior.get(i).equals("1") || model[i]==1));
        Collections.shuffle(cases, new Random(42));
        for (int i=0;i<250;i++) verify(cases.get(i));
        forwarded.set(0);
        // Duplicate the first case to obtain an even number of independently sampled texts.
        if (cases.size()%2==1) cases.add(cases.getFirst());
        long[] single = new long[cases.size()];
        long[] pair = new long[cases.size()/2];
        long start=System.nanoTime();
        try (var pool=Executors.newFixedThreadPool(4)) {
            List<Callable<Void>> tasks=new ArrayList<>();
            for (int j=0;j<pair.length;j++) {
                int i=j*2;
                tasks.add(()->{
                    long a=System.nanoTime();
                    verify(cases.get(i));
                    long b=System.nanoTime();
                    verify(cases.get(i+1));
                    long c=System.nanoTime();
                    single[i]=b-a;
                    single[i+1]=c-b;
                    pair[i/2]=c-a;
                    return null;
                });
            }
            for (var f:pool.invokeAll(tasks)) f.get();
        }
        double qps=single.length*1e9/(System.nanoTime()-start);
        System.out.printf(Locale.ROOT,
                "{\"requests\":%d,\"forwarded\":%d,\"qps\":%.2f,\"p95_ms\":%.3f,\"pair_p95_ms\":%.3f}%n",
                single.length,forwarded.get(),qps,p95(single),p95(pair));
        CLIENT.close();
    }
}
