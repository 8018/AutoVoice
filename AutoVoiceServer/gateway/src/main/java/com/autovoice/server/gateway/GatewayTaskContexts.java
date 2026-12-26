package com.autovoice.server.gateway;

import com.autovoice.server.businesscatalog.context.TaskContext;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Connection-scoped generic task context registry ({@code task_context_v1}).
 *
 * <p>Entries are keyed by {@code originRecordId}; {@code ver} is monotonic for that key across
 * both publish and close. A stale publish/close is rejected without mutating state. Close keeps
 * a small tombstone (latest version) so a delayed publish from an earlier version cannot revive
 * the context. The registry belongs to {@link GatewayConnection} and is cleared when the
 * connection closes.</p>
 */
final class GatewayTaskContexts {

    record Snapshot(String domain, long ver, JsonNode context) {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private record Entry(long ver, String domain, JsonNode context, boolean closed) {
    }

    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    /**
     * Apply a validated context_publish. Returns {@code null} on success, otherwise the error
     * code to send ({@code INVALID_REQUEST}, {@code BAD_SESSION} or {@code STALE_CONTEXT}).
     */
    synchronized String publish(String connectionSessionId, Map<String, Object> payload) {
        TaskContext.Publish publish;
        try {
            publish = TaskContext.parsePublish(payload);
        } catch (IllegalArgumentException invalid) {
            return "INVALID_REQUEST";
        }
        if (!publish.sessionId().equals(connectionSessionId)) return "BAD_SESSION";
        Entry previous = entries.get(publish.originRecordId());
        if (previous != null && publish.ver() <= previous.ver()) return TaskContext.STALE_CONTEXT;
        try {
            entries.put(publish.originRecordId(),
                    new Entry(publish.ver(), publish.domain(), JSON.readTree(publish.contextJson()), false));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return "INVALID_REQUEST";
        }
        return null;
    }

    /**
     * Apply a validated context_close. Returns {@code null} on success, otherwise the error code.
     * Closing an unknown context is accepted and records its version as a tombstone.
     */
    synchronized String close(String connectionSessionId, Map<String, Object> payload) {
        TaskContext.Close close;
        try {
            close = TaskContext.parseClose(payload);
        } catch (IllegalArgumentException invalid) {
            return "INVALID_REQUEST";
        }
        if (!close.sessionId().equals(connectionSessionId)) return "BAD_SESSION";
        Entry previous = entries.get(close.originRecordId());
        if (previous != null && close.ver() < previous.ver()) return TaskContext.STALE_CONTEXT;
        String domain = previous == null ? null : previous.domain();
        entries.put(close.originRecordId(), new Entry(close.ver(), domain, null, true));
        return null;
    }

    /** Active (published, not closed) contexts, keyed by originRecordId. */
    synchronized Map<String, Snapshot> snapshot() {
        Map<String, Snapshot> active = new LinkedHashMap<>();
        entries.forEach((id, entry) -> {
            if (!entry.closed()) active.put(id, new Snapshot(entry.domain(), entry.ver(), entry.context().deepCopy()));
        });
        return Map.copyOf(active);
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized void clear() {
        entries.clear();
    }
}
