package com.autovoice.server.gateway;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static com.autovoice.server.gateway.TurnAdmission.*;

/**
 * Run from AutoVoiceServer/gateway after :gateway:testClasses, one fresh JVM per size:
 * java -Xms128m -Xmx128m -cp "build/classes/java/main;build/classes/java/test"
 * com.autovoice.server.gateway.AdmissionProbe 4096
 * N includes the newly registered tail. Cleanup targets that same ref after virtual TTL.
 * The other N-1 entries remain in the list (delayed maintenance). The separate contention
 * phase measures monitor acquisition against one continuous duplicate scanner.
 */
public final class AdmissionProbe {
    private static final int SAMPLES = 4000;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static Identity id(int i) { return new Identity(1, "u" + i, "s" + i, null); }

    public static void main(String[] args) throws InterruptedException {
        int n = Integer.parseInt(args[0]);
        var clock = new AtomicLong();
        var turns = new TurnAdmission<Integer>(1, clock::get);
        var heap = ManagementFactory.getMemoryMXBean();
        long peak = 0;
        long start = System.nanoTime();
        for (int i = 1; i < n; i++) {
            var entry = turns.register(id(i));
            check(turns.finish(entry.ref(), Outcome.COMPLETE).decision() == Decision.FINISHED);
        }
        long fill = System.nanoTime() - start;
        long[][] times = new long[5][SAMPLES];
        for (int i = -2000; i < SAMPLES; i++) {
            var key = id(n + 2000 + i);
            long a = System.nanoTime();
            var entry = turns.register(key);
            long b = System.nanoTime();
            var confirm = turns.confirm(entry.ref(), Evidence.FINAL_ASR);
            long c = System.nanoTime();
            var reject = turns.register(key);
            long d = System.nanoTime();
            check(confirm.decision() == Decision.CONFIRMED && reject.decision() == Decision.DUPLICATE);
            turns.finish(entry.ref(), Outcome.COMPLETE);
            clock.addAndGet(120_000_000_000L);
            long e = System.nanoTime();
            var cleaned = turns.cleanup(entry.ref());
            long f = System.nanoTime();
            check(cleaned.decision() == Decision.CLEANED);
            if (i >= 0) {
                times[0][i] = b - a;
                times[1][i] = c - b;
                times[2][i] = d - c;
                times[3][i] = f - e;
                peak = Math.max(peak, heap.getHeapMemoryUsage().getUsed());
            }
        }
        var tail = id(n);
        check(turns.register(tail).decision() == Decision.REGISTERED);
        var running = new AtomicBoolean(true);
        var ready = new java.util.concurrent.CountDownLatch(1);
        var scanner = Thread.ofPlatform().start(() -> {
            while (running.get()) {
                turns.register(tail);
                ready.countDown();
            }
        });
        ready.await();
        for (int i = 0; i < SAMPLES; i++) {
            long before = System.nanoTime();
            synchronized (turns) { times[4][i] = System.nanoTime() - before; }
            Thread.yield();
        }
        running.set(false);
        scanner.join();
        System.out.printf("n=%d fill%d_ns=%d sampledHeapBytes=%d", n, n-1, fill, peak);
        int j = 0;
        for (String name : new String[]{"register","confirm","reject","cleanup","contendedLock"}) {
            var samples = times[j++];
            Arrays.sort(samples);
            System.out.printf(" %s_ns_p95/p99=%d/%d", name, samples[3799], samples[3959]);
        }
        System.out.println();
    }
}
