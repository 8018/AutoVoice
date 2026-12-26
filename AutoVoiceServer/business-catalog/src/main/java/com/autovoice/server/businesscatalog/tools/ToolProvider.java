package com.autovoice.server.businesscatalog.tools;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.ToolExecutor;

import java.util.List;

/** 提供当前应注入 LLM 的启用的工具列表（car_control + MCP 工具合并）。 */
public interface ToolProvider {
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
