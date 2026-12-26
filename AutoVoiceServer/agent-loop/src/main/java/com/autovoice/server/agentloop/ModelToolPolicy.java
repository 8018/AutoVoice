package com.autovoice.server.agentloop;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Application-owned interpretation of tool calls. The transport owns the supplier protocol,
 * tool snapshot and lifetime. A policy is stateless and cannot execute tools itself.
 */
public interface ModelToolPolicy {
    ModelToolPolicy NONE = new ModelToolPolicy() {};
    enum Channel { TEXT, AUDIO }

    default Optional<Reply> beforeAudio(SessionContext context) { return Optional.empty(); }
    default String prompt(Channel channel, SessionContext context, List<FunctionTool> tools) { return ""; }
    default List<FunctionTool> visible(List<FunctionTool> tools, SessionContext context) { return tools; }
    default Optional<String> rejection(String name, List<FunctionTool> tools) { return Optional.empty(); }
    default String bind(AgentToolCall call, SessionContext context, String input) { return call.argumentsJson(); }
    default ToolCallTrace trace(AgentToolCall call, TelemetryRecorder recorder, String turnId, String input) {
        return ToolCallTrace.NONE;
    }
    default boolean ownsTerminal(String tool) { return false; }
    default Reply terminal(String name, String arguments, String source) throws IOException {
        throw new IOException("unsupported terminal tool: " + name);
    }
    default Optional<Reply> afterTools(List<AgentToolResult> results, List<FunctionTool> tools) {
        return Optional.empty();
    }
}
