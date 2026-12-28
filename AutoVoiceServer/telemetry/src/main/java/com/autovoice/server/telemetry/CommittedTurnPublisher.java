package com.autovoice.server.telemetry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/** The writer sends only committed ids. The broker redacts each result for its subscriber. */
@Component
@ConditionalOnProperty(prefix = "autovoice.telemetry", name = {"enabled", "v2-enabled"}, havingValue = "true")
final class CommittedTurnPublisher implements TelemetryV2LivePublisher {
    private final TelemetryV2QueryService queries;
    private final LiveTailBroker broker;

    CommittedTurnPublisher(TelemetryV2QueryService queries, LiveTailBroker broker) {
        this.queries = queries;
        this.broker = broker;
    }

    @Override
    public void stopPublishing() {
        broker.close();
    }

    @Override
    public void publishTurnIds(List<String> turnIds) {
        broker.publish(queries.committedTurns(turnIds));
    }
}
