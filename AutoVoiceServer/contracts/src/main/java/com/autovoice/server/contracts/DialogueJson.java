package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Strict wire primitives. Never coerce strings, floating point revisions, or booleans. */
record DialogueJson(JsonNode object) {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final long MAX_INTEGER = 9_007_199_254_740_991L;
    static JsonNode node(Object value) {
        return new DialogueJson(value instanceof JsonNode json ? json : MAPPER.valueToTree(value)).object();
    }
    DialogueJson {
        if (object == null || !object.isObject()) throw bad("object required");
        if (object.toString().getBytes(StandardCharsets.UTF_8).length > 65_536) throw bad("payload too large");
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
    static String text(String value,String key,int max) {
        if(value==null || value.isBlank() || value.codePointCount(0,value.length())>max) throw bad(key+" has invalid length");
        return value;
    }
    static String id(JsonNode node,String key) { return id(text(node,key,128)); }
    static String id(String value) {
        if(value==null || !value.matches("[A-Za-z0-9_-]{1,128}")) throw bad("invalid identity");
        return value;
    }
    static String optionalId(JsonNode node,String key) { return node.has(key)?id(node,key):null; }
    static long integer(JsonNode node,String key) {
        JsonNode value=node.get(key);
        if(value==null || !value.isIntegralNumber() || !value.canConvertToLong()) throw bad(key+" must be an integer");
        return integer(value.longValue());
    }
    static long integer(long value) { if(value<0 || value>MAX_INTEGER) throw bad("integer outside safe range"); return value; }
    static <E extends Enum<E>> E enumeration(JsonNode node,String key,Class<E> type) {
        try { return Enum.valueOf(type,text(node,key,128)); } catch(RuntimeException ex) { throw bad("invalid "+key); }
    }
    static IllegalArgumentException bad(String reason) { return new IllegalArgumentException("invalid business dialogue: "+reason); }
}
