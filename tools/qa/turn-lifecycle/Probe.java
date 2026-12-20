package review;

import java.util.*;
import java.util.concurrent.*;

public final class Probe {
    public static final Map<String,long[]> timers = new ConcurrentHashMap<>();
    public static final Map<String,Long> orders = new ConcurrentHashMap<>();
    public static final Queue<Map<String,Object>> rows = new ConcurrentLinkedQueue<>();
    private static final Map<Object,Integer> objects = new IdentityHashMap<>();
    private static int next;

    public static synchronized void frame(Object key, String phase, long epoch, int bytes, String kind) {
        int id = objects.computeIfAbsent(key, ignored -> ++next);
        rows.add(Map.of("event",phase,"epoch",epoch,"object",id,"bytes",bytes,
                "kind",kind,"ns",System.nanoTime()));
        if (phase.equals("release")) objects.remove(key);
    }

    public static synchronized boolean complete() {
        return next > 0 && objects.isEmpty();
    }
}
