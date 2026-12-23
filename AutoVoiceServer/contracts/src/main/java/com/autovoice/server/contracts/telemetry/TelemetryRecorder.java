package com.autovoice.server.contracts.telemetry;

import java.util.Map;

/** 链路事件记录器（插桩 SPI）：按 utteranceId 记录单阶段事件。实现可为存储/转发/Noop。 */
public interface TelemetryRecorder {

    void record(String utteranceId, TelemetryEvent event);

    /** Whether downstream telemetry storage explicitly opted into retaining L2 transcript/reply text. */
    default boolean capturesTranscripts() {
        return false;
    }

    /** The ordinary event stays redacted. Only an explicitly enabled diagnostic store
     * may retain the separate recognition text in its restricted round view. */
    default void recordRecognition(String utteranceId, TelemetryEvent event, String transcript) {
        record(utteranceId, event);
    }

    /** Only the restricted dev quality view may resolve private navigation references. */
    default void recordNavigation(String id, TelemetryEvent event, Map<String,String> labels) {
        record(id, event);
    }

    default void record(String utteranceId, String stage, String level, Map<String, Object> payload) {
        record(utteranceId, new TelemetryEvent(stage, System.currentTimeMillis(), level, payload));
    }
}
