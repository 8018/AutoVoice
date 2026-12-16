package com.autovoice.server.telemetry;

import java.util.*;

final class QualityAccumulator {
    private final Map<String,Map<String,Long>> counts = new HashMap<>();
    private final List<Long> spans = new ArrayList<>();
    private long bad, conflicts;
    private int total;

    QualityAccumulator() {
        QualityReducer.STATES.forEach((key,values) -> {
            var group = new LinkedHashMap<String,Long>();
            values.forEach(v -> group.put(v,0L));
            counts.put(key,group);
        });
    }

    void accept(QualityFact f) {
        total++;
        if (f.badPayload()) bad++;
        if (f.conflict()) conflicts++;
        if (f.spanMs() != null) spans.add(f.spanMs());
        count("arbiter",f.arbiter());
        count("execution",f.execution());
        count("playback",f.playback());
        count("primary",f.primary());
        count("cache",f.cache());
        count("route",f.route());
        count("spanState",f.spanState());
    }

    private void count(String group, String value) {
        counts.get(group).merge(value,1L,Long::sum);
    }

    static Long rank(List<Long> sorted, int p) {
        return sorted.isEmpty() ? null : sorted.get((int)((sorted.size() * (long)p + 99) / 100 - 1));
    }

    Map<String,Object> finish(QualityWindow w, String snapshot, long missingStart, List<String> devices) {
        Collections.sort(spans);
        Map<String,Object> span = new HashMap<>(counts.get("spanState"));
        for (int p : List.of(50,95,99)) span.put("p"+p+"Ms",rank(spans,p));
        span.put("meanMs",spans.isEmpty() ? null : spans.stream().mapToLong(Long::longValue).average().orElseThrow());
        Map<String,Object> out = new HashMap<>(counts);
        out.remove("spanState");
        out.put("span",span);
        out.put("metricVersion","v1");
        out.put("asOfMs",System.currentTimeMillis());
        out.put("snapshot",snapshot);
        out.put("from",w.from());
        out.put("to",w.to());
        out.put("device",w.device());
        out.put("devices",devices);
        out.put("total",total);
        out.put("abnormal",total - counts.get("primary").get("none"));
        out.put("badPayloadRounds",bad);
        out.put("conflictRounds",conflicts);
        out.put("missingStart",missingStart);
        return out;
    }
}
