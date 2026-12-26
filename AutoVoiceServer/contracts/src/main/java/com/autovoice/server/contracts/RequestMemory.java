package com.autovoice.server.contracts;

import java.util.HashSet;
import java.util.List;

import static com.autovoice.server.contracts.WireSnapshot.*;

public record RequestMemory(String conversationId, String requestId, long version, List<Turn> turns) {
    public static final String CAPABILITY = "request_memory_v1";
    public static final String FIELD = "requestMemory";

    public record Turn(String requestId, String userText, String replyText) {
        public Turn {
            id(requestId);
            text(userText, "userText", 2048);
            if (replyText == null || replyText.length() > 2048) throw bad("replyText");
        }
    }

    public RequestMemory {
        id(conversationId);
        id(requestId);
        integer(version);
        turns = List.copyOf(turns);
        if (turns.size() > 16 || version < turns.size()) throw bad("memory version or size");
        var ids = new HashSet<String>();
        ids.add(requestId);
        for (Turn turn : turns) if (!ids.add(turn.requestId())) throw bad("duplicate memory turn");
    }

    public static List<Turn> boundTurns(SessionContext ctx) {
        if (ctx == null || !(ctx.attrs().get(FIELD) instanceof RequestMemory memory)) return List.of();
        if (!memory.conversationId.equals(ctx.attrs().get("conversationId")) || !memory.requestId.equals(ctx.attrs().get("requestId")))
            throw bad("memory binding");
        return memory.turns;
    }
}
