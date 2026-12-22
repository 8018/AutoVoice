package com.autovoice.server.contracts;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Negotiated gateway port. Only the application can install a turn and a tool invocation. */
public interface NavigationTurns {
    String CONNECTION = "navigationConnection";
    String READ_ONLY = "readOnlyNavigationService";
    String INPUT = "navigationInput";

    record Connection(String sessionId, String epoch, NavigationTurns service) {}
    record Base(String taskId, long revision, String interactionId) {}
    record Input(String turnId, Base base, String expectationId) {}
    record Proposal(String turnId, Base base, String kind, String purpose, List<String> preferences,
                    List<String> requirements, String queryRef, List<Map<String,Object>> stops) {
        public Proposal {
            preferences = List.copyOf(preferences);
            requirements = List.copyOf(requirements);
            stops = List.copyOf(stops);
        }
    }

    static Connection connection(SessionContext context) {
        return context != null && context.attrs().get(CONNECTION) instanceof Connection c ? c : null;
    }

    static boolean protects(SessionContext context) {
        return connection(context) != null || context != null && context.attrs().get(READ_ONLY) instanceof NavigationTurns;
    }

    boolean available();
    CompletableFuture<Reply> complete(SessionContext context, String text, String utteranceId, LlmProvider model);
    default CompletableFuture<Reply> complete(SessionContext context, String text, String utteranceId,
                                               LlmProvider model, StageGate gate) {
        return gate.tryStart() ? complete(context, text, utteranceId, model) : OperationSink.revoked();
    }
    CompletableFuture<Map<String,Object>> query(Connection connection, Map<String,Object> request);

    default CompletableFuture<Map<String,Object>> query(Connection connection, Map<String,Object> request,
                                                         StageGate gate) {
        gate.start();
        return query(connection, request);
    }
}
