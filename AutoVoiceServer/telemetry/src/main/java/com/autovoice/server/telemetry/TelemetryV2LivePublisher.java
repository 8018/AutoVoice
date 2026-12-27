package com.autovoice.server.telemetry;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/** Separate the writer's commit signal from the live reader's per-stream authority. */
@FunctionalInterface
public interface TelemetryV2LivePublisher {
    void publishTurnIds(List<String> turnIds);

    /** Drop pending live updates without waiting for network I/O. */
    default void stopPublishing() {}

    interface Subscriptions {
        Subscription subscribe(String device, String flavor, List<Map<String, Object>> initialTurns,
                               boolean rawAuthorized);
    }

    interface Subscription extends AutoCloseable {
        SseEmitter emitter();
        @Override void close();
    }
}
