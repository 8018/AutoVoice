package com.autovoice.server.contracts.tools;
import com.autovoice.server.contracts.SessionContext;

import java.util.List;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;

/**
 * 执行一次工具调用，返回文本结果（将作为 tool_result 回 LLM 续轮）。
 * 抛 RuntimeException 表示工具失败（错误文本由调用方兜底回 LLM）。
 */
public interface ToolExecutor {
    /** Tool failure whose public message can be returned to the agent. */
    class ToolFailure extends RuntimeException {
        private final String kind;
        public ToolFailure(String message) { super(message); kind = "UNKNOWN"; }
        public ToolFailure(String message, Throwable cause) { super(message, cause); kind = "UNKNOWN"; }
        /** Only a trusted adapter may classify a failure. Never derive it from provider text. */
        public ToolFailure(String message, Throwable cause, Enum<?> category) {
            super(message, cause);
            kind = switch (category.name()) {
                case "INVALID_ARGUMENT", "DENIED", "TRANSIENT" -> category.name();
                default -> "UNKNOWN";
            };
        }
        public String kind() { return kind; }
    }

    String execute(String toolName, String argumentsJson);

    /** Request-owned optional diagnostic context; legacy executors remain functional interfaces. */
    default String execute(String toolName, String argumentsJson, ToolCallTrace trace) {
        return execute(toolName, argumentsJson);
    }

    default String executeCall(String callId, String toolName, String argumentsJson, ToolCallTrace trace) {
        return execute(toolName, argumentsJson, trace);
    }

    /** 提供当前应注入 LLM 的启用的工具列表（car_control + MCP 工具合并）。 */
    interface ToolProvider {
        List<FunctionTool> enabledTools();

        /** Open once on the model worker. Legacy providers need no resource management. */
        default Request open(ToolExecutor executor, java.util.function.Supplier<String> prompt) {
            return new Request(enabledTools(), executor, prompt == null ? null : prompt.get(), () -> {});
        }

        default Request open(ToolExecutor executor, java.util.function.Supplier<String> prompt,
                             ToolCapability.Invocation invocation) {
            return open(executor, prompt);
        }

        /** Request-scoped authorization sees the current utterance and immutable session context. */
        default Request open(ToolExecutor executor, java.util.function.Supplier<String> prompt,
                             ToolCapability.Invocation invocation, String input, SessionContext context) {
            return open(executor, prompt, invocation);
        }

        record Request(List<FunctionTool> tools, ToolExecutor executor, String prompt,
                       Runnable release, Double temperature) implements AutoCloseable {
            public Request(List<FunctionTool> tools, ToolExecutor executor, String prompt, Runnable release) {
                this(tools, executor, prompt, release, null);
            }
            public Request { tools = List.copyOf(tools); }
            @Override public void close() { release.run(); }
        }
    }
}
