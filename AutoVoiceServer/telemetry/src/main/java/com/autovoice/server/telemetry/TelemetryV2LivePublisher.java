package com.autovoice.server.telemetry;

import java.util.List;

/** Decouples the ingest writer from the read-side Live Tail broker. */
public interface TelemetryV2LivePublisher {
    /** Called after commit with turn ids whose materialized fact changed. */
    void publishTurnIds(List<String> turnIds);
}
