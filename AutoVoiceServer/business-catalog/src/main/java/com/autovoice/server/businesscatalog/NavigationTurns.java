package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Negotiated gateway port. Only the application can install a turn and a tool invocation. */
public interface NavigationTurns extends SessionContext.Attribute {
    String CONNECTION = "navigationConnection";
    String READ_ONLY = "readOnlyNavigationService";
    String INPUT = "navigationInput";

    record Connection(String sessionId, String epoch, NavigationTurns service) implements SessionContext.Attribute {}
    record Input(String turnId, Reply.NavigationBase base, String expectationId) implements SessionContext.Attribute {}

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
