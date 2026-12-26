package com.autovoice.server.contracts.tools;
import com.autovoice.server.contracts.StageGate;

/**
 * Per-call identity passed unchanged through the generic tool pipeline.
 * Each capability owns the implementation and its redacted event projection.
 */
@FunctionalInterface
public interface ToolCallTrace {
    ToolCallTrace NONE = () -> "";
    String callId();

    default StageGate stages() { return StageGate.OPEN; }
    default ToolCallTrace diagnostics() { return this; }

    /** Preserve the original diagnostic identity across capability dispatch, even with telemetry disabled. */
    record Scoped(ToolCallTrace diagnostics, StageGate stages) implements ToolCallTrace {
        @Override public String callId() { return diagnostics.callId(); }
    }
}
