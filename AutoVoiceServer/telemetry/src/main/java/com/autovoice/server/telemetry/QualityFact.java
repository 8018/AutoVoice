package com.autovoice.server.telemetry;

record QualityFact(String utteranceId, String deviceId, long startMs, Long endMs,
                   Long spanMs, String spanState, String arbiter, String execution,
                   String playback, String primary, String cache, String route,
                   boolean conflict, boolean badPayload, String asrCloud, String asrLocal) {
    QualityFact withRecognition(String cloud, String local) {
        return new QualityFact(utteranceId, deviceId, startMs, endMs, spanMs, spanState,
                arbiter, execution, playback, primary, cache, route, conflict, badPayload, cloud, local);
    }

    @Override public String toString() { return "QualityFact[" + utteranceId + "]"; }
}
