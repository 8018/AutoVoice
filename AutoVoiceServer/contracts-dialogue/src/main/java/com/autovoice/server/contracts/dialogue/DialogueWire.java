package com.autovoice.server.contracts.dialogue;

import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.RequestMemory.Turn;
import com.autovoice.server.contracts.WireSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Package-private JSON boundary. No mapper or tree appears in a published signature. */
interface DialogueWire {
    static String text(String value, String key, int max) { return WireSnapshot.text(value, key, max); }
    static String id(String value) { return WireSnapshot.id(value); }
    static long integer(long value) { return WireSnapshot.integer(value); }
    static IllegalArgumentException bad(String reason) { return WireSnapshot.bad(reason); }
    static JsonNode node(Object value) {
        // Proposal validation also accepts maps with typed directives. Never retain the codec in a contract.
        JsonNode object = value instanceof JsonNode json ? json : new ObjectMapper().valueToTree(value);
        if (object == null || !object.isObject()) throw bad("object required");
        if (object.toString().getBytes(StandardCharsets.UTF_8).length > 65_536) throw bad("payload too large");
        return object;
    }

    static void fields(JsonNode node, String... allowed) {
        if (node == null || !node.isObject()) throw bad("object required");
        Set<String> names = Set.of(allowed);
        node.fieldNames().forEachRemaining(key -> { if (!names.contains(key)) throw bad("unexpected field " + key); });
    }
    static String text(JsonNode node, String key, int max) {
        JsonNode value=node.get(key);
        if (value==null || !value.isTextual()) throw bad(key+" must be text");
        return text(value.textValue(),key,max);
    }
    static String id(JsonNode node,String key) { return id(text(node,key,128)); }
    static String optionalId(JsonNode node,String key) { return node.has(key)?id(node,key):null; }
    static long integer(JsonNode node,String key) {
        JsonNode value=node.get(key);
        if(value==null || !value.isIntegralNumber() || !value.canConvertToLong()) throw bad(key+" must be an integer");
        return integer(value.longValue());
    }
    static <E extends Enum<E>> E enumeration(JsonNode node,String key,Class<E> type) {
        try { return Enum.valueOf(type,text(node,key,128)); } catch(RuntimeException ex) { throw bad("invalid "+key); }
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

}
