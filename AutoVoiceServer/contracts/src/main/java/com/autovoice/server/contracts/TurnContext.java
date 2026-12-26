package com.autovoice.server.contracts;

import java.util.List;
import java.util.function.Predicate;

/** Immutable evidence for history and safety consumers. Domain summaries belong to the business catalog. */
public interface TurnContext extends SessionContext.Attribute {
    String FIELD = "turnContext";
    String CAPABILITY = "turn_context_v1";

    record Exchange(String user, String assistant) {}

    List<Exchange> history();
    TurnContext filtered(Predicate<String> allowed);

    static TurnContext from(SessionContext ctx) {
        return ctx != null && ctx.attrs().get(FIELD) instanceof TurnContext turn ? turn : null;
    }
}
