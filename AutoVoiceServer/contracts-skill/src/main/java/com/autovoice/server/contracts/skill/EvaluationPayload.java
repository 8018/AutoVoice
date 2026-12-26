package com.autovoice.server.contracts.skill;

import com.autovoice.server.contracts.WireSnapshot;
import java.util.*;

/** Keep the concrete runtime class at every level, including inferred generic arguments. */
final class EvaluationPayload {
    private EvaluationPayload() {}

    static <T> T snapshot(T value) {
        if (value == null) return null;
        // getClass() erases T. Reify the actual class of this instance, never cast an arbitrary copy to T.
        @SuppressWarnings("unchecked")
        Class<? extends T> type = (Class<? extends T>) value.getClass();
        return type.cast(copy(value, 0));
    }

    private static Object copy(Object value, int depth) {
        if (depth > 64) throw new IllegalArgumentException("cyclic or deeply nested payload");
        if (value == null) return null;
        Object result = switch (value) {
            case List<?> list -> listCopy(list, depth);
            case Map<?, ?> map -> mapCopy(map, depth);
            case Set<?> set -> setCopy(set, depth);
            default -> WireSnapshot.snapshotData(value);
        };
        if (value.getClass() != result.getClass())
            throw new IllegalArgumentException("unsupported evaluation payload type " + value.getClass().getName());
        return result;
    }

    private static List<?> listCopy(List<?> source, int depth) {
        List<Object> values = source instanceof LinkedList<?> ? new LinkedList<>() : new ArrayList<>();
        for (Object item : source) values.add(copy(item, depth + 1));
        if (source instanceof LinkedList<?> || source instanceof ArrayList<?>) return values;
        if (source.getClass() == Collections.emptyList().getClass()) return Collections.emptyList();
        if (source.getClass() == Collections.singletonList(null).getClass())
            return Collections.singletonList(values.getFirst());
        if (source.getClass() == Arrays.asList().getClass()) return Arrays.asList(values.toArray());
        var view = Collections.unmodifiableList(values);
        if (source.getClass() == view.getClass()) return view;
        var immutable = values.stream().toList();
        if (source.getClass() == immutable.getClass()) return immutable;
        return List.copyOf(values);
    }

    private static Map<?, ?> mapCopy(Map<?, ?> source, int depth) {
        Map<String, Object> values = switch (source) {
            case SortedMap<?, ?> sorted -> {
                if (sorted.comparator() != null) throw new IllegalArgumentException("custom map comparator");
                yield new TreeMap<>();
            }
            case LinkedHashMap<?, ?> ignored -> new LinkedHashMap<>();
            default -> new HashMap<>();
        };
        source.forEach((key, item) -> {
            if (!(key instanceof String name)) throw new IllegalArgumentException("non-string key");
            values.put(name, copy(item, depth + 1));
        });
        if (source instanceof HashMap<?, ?> || source instanceof TreeMap<?, ?>) return values;
        if (source.getClass() == Collections.emptyMap().getClass()) return Collections.emptyMap();
        if (source.getClass() == Collections.singletonMap("", null).getClass()) {
            var entry = values.entrySet().iterator().next();
            return Collections.singletonMap(entry.getKey(), entry.getValue());
        }
        var view = Collections.unmodifiableMap(values);
        if (source.getClass() == view.getClass()) return view;
        return Map.copyOf(values);
    }

    private static Set<?> setCopy(Set<?> source, int depth) {
        Set<Object> values = switch (source) {
            case SortedSet<?> sorted -> {
                if (sorted.comparator() != null) throw new IllegalArgumentException("custom set comparator");
                yield new TreeSet<>();
            }
            case LinkedHashSet<?> ignored -> new LinkedHashSet<>();
            default -> new HashSet<>();
        };
        for (Object item : source) values.add(copy(item, depth + 1));
        if (source instanceof HashSet<?> || source instanceof TreeSet<?>) return values;
        if (source.getClass() == Collections.emptySet().getClass()) return Collections.emptySet();
        if (source.getClass() == Collections.singleton(null).getClass()) return Collections.singleton(values.iterator().next());
        var view = Collections.unmodifiableSet(values);
        if (source.getClass() == view.getClass()) return view;
        return Set.copyOf(values);
    }
}
