package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.SessionContext;
import java.util.concurrent.CompletableFuture;

// Exercise the connection's real authority and operation registry without editing the gateway.
public final class Admission implements OperationSink {
    private final TurnAdmission<String> turns = new TurnAdmission<>(1);
    private final GatewayConnection.Operations operations = new GatewayConnection.Operations();
    private final TurnAdmission.Registration voice;

    public Admission(SessionContext context, String id) {
        voice = turns.register(new TurnAdmission.Identity(1, id, "s", null));
        var start = turns.offerAndConfirm(voice.ref(), "voice", TurnAdmission.Evidence.FINAL_ASR);
        if (start.start() == null) throw new AssertionError("voice admission");
        new GatewayConnection.Owner(context, voice.permit(), null, operations);
    }

    public Authority cancellationRegistrar() { return operations; }
    public CompletableFuture<?> stop() { return voice.permit().revoked(); }

    public void revoke(String cause) {
        var change = switch (cause) {
            case "SUPERSEDED" -> turns.offerText(new TurnAdmission.Identity(1, "next", "text", "req"), "next");
            case "CANCELLED" -> turns.finish(voice.ref(), TurnAdmission.Outcome.CANCELLED);
            case "CONNECTION_CLOSED" -> turns.close();
            default -> throw new AssertionError(cause);
        };
        change.wake();
        if (change.actions().size() != 1 || change.actions().getFirst().ref() != voice.ref()
                || !voice.permit().reason().name().equals(cause)) throw new AssertionError(cause);
        operations.cancel();
    }
}
