package com.autovoice.server.telemetry;

record QualityFact(String utteranceId, String deviceId, long startMs, Long endMs,
                   Long spanMs, String spanState, String arbiter, String execution,
                   String playback, String primary, String cache, String route,
                   boolean conflict, boolean badPayload) {}
