package com.autovoice.server.contracts;

/**
 * Per-call identity passed unchanged through the generic tool pipeline.
 * Each capability owns the implementation and its redacted event projection.
 */
@FunctionalInterface
public interface ToolCallTrace {
    ToolCallTrace NONE = () -> "";
    String callId();
}
