package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;

import static com.autovoice.server.contracts.DialogueJson.*;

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

    public static RequestMemory parse(Object value, String conversation, String request) {
        JsonNode n = node(value);
        fields(n, "conversationId", "requestId", "version", "turns");
        if (!conversation.equals(id(n, "conversationId")) || !request.equals(id(n, "requestId"))) throw bad("memory scope");
        var items = n.path("turns");
        if (!items.isArray() || items.size() > 16) throw bad("memory turns");
        var turns = new ArrayList<Turn>();
        for (var item : items) {
            fields(item, "requestId", "userText", "replyText");
            if (!item.path("replyText").isTextual()) throw bad("replyText");
            turns.add(new Turn(id(item, "requestId"), text(item, "userText", 2048), item.get("replyText").textValue()));
        }
        return new RequestMemory(conversation, request, integer(n, "version"), turns);
    }

    public static void appendMessages(SessionContext ctx, BiConsumer<String, String> append) {
        if (ctx == null || !(ctx.attrs().get(FIELD) instanceof RequestMemory memory)) return;
        if (!memory.conversationId.equals(ctx.attrs().get("conversationId")) || !memory.requestId.equals(ctx.attrs().get("requestId")))
            throw bad("memory binding");
        for (var turn : memory.turns) {
            append.accept("user", turn.userText);
            if (!turn.replyText.isBlank()) append.accept("assistant", turn.replyText);
        }
    }
}
