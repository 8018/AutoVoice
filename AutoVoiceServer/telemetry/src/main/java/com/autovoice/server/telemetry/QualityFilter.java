package com.autovoice.server.telemetry;

import java.util.Map;

record QualityFilter(Map<String,String> params) {
    QualityFilter {
        params = Map.copyOf(params);
        for (var key : params.keySet()) {
            switch (key) {
                case "abnormal" -> {
                    if (!"true".equals(params.get(key))) throw new IllegalArgumentException();
                }
                case "primary","execution","arbiter","playback","spanState" -> {
                    if (!QualityReducer.STATES.get(key).contains(params.get(key))) throw new IllegalArgumentException();
                }
                case "minMs","maxMs" -> {
                    if (Long.parseLong(params.get(key)) < 0) throw new IllegalArgumentException();
                }
                default -> throw new IllegalArgumentException();
            }
        }
        if (Long.parseLong(params.getOrDefault("minMs","0")) >=
                Long.parseLong(params.getOrDefault("maxMs",Long.toString(Long.MAX_VALUE))))
            throw new IllegalArgumentException();
    }

    boolean matches(QualityFact f) {
        for (var entry : params.entrySet()) {
            String value = entry.getValue();
            boolean match = switch (entry.getKey()) {
                case "abnormal" -> !"none".equals(f.primary());
                case "primary" -> value.equals(f.primary());
                case "execution" -> value.equals(f.execution());
                case "arbiter" -> value.equals(f.arbiter());
                case "playback" -> value.equals(f.playback());
                case "spanState" -> value.equals(f.spanState());
                case "minMs" -> f.spanMs() != null && f.spanMs() >= Long.parseLong(value);
                case "maxMs" -> f.spanMs() != null && f.spanMs() < Long.parseLong(value);
                default -> false;
            };
            if (!match) return false;
        }
        return true;
    }
}
