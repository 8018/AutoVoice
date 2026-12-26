package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Owned JSON object. Only transport-neutral snapshot operations are public. */
public record WireSnapshot(Map<String, Object> values) {
    public WireSnapshot {
        values = snapshot(values);
    }

    static final long MAX_INTEGER = 9_007_199_254_740_991L;
    /** Own every JSON container, including nested arrays and objects, preserving order and JSON nulls. */
    public static Map<String, Object> snapshot(Map<String, ?> source) {
        return snapshotMap(source, 0, false);
    }

    static Object scalar(Object value) {
        // intent.schema.json allows scalar slot values only. Number also has mutable implementations.
        if (!(value instanceof String || value instanceof Boolean || value instanceof Byte
                || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double || (value != null && (value.getClass() == java.math.BigDecimal.class
                || value.getClass() == java.math.BigInteger.class)))) throw new IllegalArgumentException("non-scalar slot value");
        return value;
    }

    public static List<Map<String, Object>> snapshotStops(List<Map<String, Object>> stops) {
        return stops.stream().map(WireSnapshot::new).map(WireSnapshot::values).toList();
    }

    // In-process attributes also hold live SPI handles (clock, connection, invocation).
    static Map<String, Object> attributes(Map<String, ?> source) {
        return snapshotMap(source, 0, true);
    }

    private static Map<String, Object> snapshotMap(Map<?, ?> source, int depth, boolean internal) {
        var copy = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> {
            if (!(key instanceof String name)) throw bad("non-string key");
            if (internal && depth == 0 && (value instanceof SessionContext.Attribute
                    || value instanceof RequestMemory
                    || ("requestClock".equals(name) && value instanceof java.time.Clock))) {
                copy.put(name, value);
            } else {
                copy.put(name, snapshotValue(value, depth + 1, internal));
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    /** Internal JSON-shaped data only. Unlike attributes, no live handles are accepted. */
    public static Object snapshotData(Object value) {
        return snapshotValue(value, 1, true);
    }

    private static JsonNode copyTree(JsonNode node, int depth) {
        if (depth > 64) throw bad("cyclic or deeply nested tree");
        var factory = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        if (node.isObject()) {
            var copy = factory.objectNode();
            node.fields().forEachRemaining(e -> copy.set(e.getKey(), copyTree(e.getValue(), depth + 1)));
            return copy;
        }
        if (node.isArray()) {
            var copy = factory.arrayNode();
            node.forEach(item -> copy.add(copyTree(item, depth + 1)));
            return copy;
        }
        if (node.isBinary() || node.isPojo() || node.isMissingNode()
                || node.getClass().getPackage() != factory.getClass().getPackage())
            throw bad("unsupported tree value");
        if (node.isNumber()) snapshotValue(node.numberValue(), depth, false);
        return node;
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
        if (internal && value instanceof byte[] bytes) return bytes.clone();
        if (internal && value instanceof JsonNode node) return copyTree(node, depth);
        if (value == null || value instanceof String || value instanceof Boolean ||
                value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long ||
                value instanceof Float || value instanceof Double || value.getClass() == java.math.BigDecimal.class ||
                value.getClass() == java.math.BigInteger.class) return value;
        throw bad("unsupported wire value");
    }

    public static String text(String value,String key,int max) {
        if(value==null || value.isBlank() || value.codePointCount(0,value.length())>max) throw bad(key+" has invalid length");
        return value;
    }
    public static String id(String value) {
        if(value==null || !value.matches("[A-Za-z0-9_-]{1,128}")) throw bad("invalid identity");
        return value;
    }
    public static long integer(long value) { if(value<0 || value>MAX_INTEGER) throw bad("integer outside safe range"); return value; }
    public static IllegalArgumentException bad(String reason) { return new IllegalArgumentException("invalid business dialogue: "+reason); }
}
