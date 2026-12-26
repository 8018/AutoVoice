package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Strict wire primitives. Never coerce strings, floating point revisions, or booleans. */
public record DialogueJson() {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final long MAX_INTEGER = 9_007_199_254_740_991L;
    static JsonNode node(Object value) {
        JsonNode object = value instanceof JsonNode json ? json : MAPPER.valueToTree(value);
        if (object == null || !object.isObject()) throw bad("object required");
        if (object.toString().getBytes(StandardCharsets.UTF_8).length > 65_536) throw bad("payload too large");
        return object;
    }

    /** Own every JSON container, including nested arrays and objects, preserving order and JSON nulls. */
    public static Map<String, Object> snapshot(Map<String, ?> source) {
        return snapshotMap(source, 0, false);
    }

    static List<Map<String, Object>> snapshotStops(List<Map<String, Object>> stops) {
        return stops.stream().map(DialogueJson::snapshot).toList();
    }

    // In-process attributes also hold live SPI handles (clock, connection, invocation).
    static Map<String, Object> attributes(Map<String, ?> source) {
        return snapshotMap(source, 0, true);
    }

    private static Map<String, Object> snapshotMap(Map<?, ?> source, int depth, boolean internal) {
        var copy = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> {
            if (!(key instanceof String name)) throw bad("non-string key");
            copy.put(name, snapshotValue(value, depth + 1, internal));
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Object snapshotValue(Object value, int depth, boolean internal) {
        if (depth > 64) throw bad("cyclic or deeply nested value");
        if (value instanceof Map<?, ?> map) return snapshotMap(map, depth, internal);
        if (value instanceof List<?> list)
            return list.stream().map(item -> snapshotValue(item, depth + 1, internal)).toList();
        if (internal && value instanceof Set<?> set) {
            var copy = new LinkedHashSet<>();
            for (var item : set) copy.add(snapshotValue(item, depth + 1, true));
            return Collections.unmodifiableSet(copy);
        }
        if (internal || value == null || value instanceof String || value instanceof Boolean ||
                value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long ||
                value instanceof Float || value instanceof Double || value.getClass() == java.math.BigDecimal.class ||
                value.getClass() == java.math.BigInteger.class) return value;
        throw bad("unsupported wire value");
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
