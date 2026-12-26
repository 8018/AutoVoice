package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolCallTrace;

import java.util.function.BiFunction;

/**
 * ToolExecutor 薄适配器：把"按工具名路由执行"的 lambda 包装为契约接口。
 * 生产装配时 lambda = registry 的按名路由（Task 5）；测试注入假 lambda。
 */
public final class McpToolExecutor implements ToolExecutor {

    @FunctionalInterface public interface TracedCall { String call(String name,String args,ToolCallTrace trace); }
    private final BiFunction<String, String, String> callFn;
    private final TracedCall tracedCall;

    public McpToolExecutor(BiFunction<String, String, String> callFn) {
        this.callFn = callFn;
        this.tracedCall = null;
    }

    private McpToolExecutor(TracedCall call, boolean contextual) { this.callFn=null;this.tracedCall=call; }
    public static McpToolExecutor traced(TracedCall call) { return new McpToolExecutor(call,true); }

    @Override
    public String execute(String toolName, String argumentsJson) {
        return execute(toolName,argumentsJson,ToolCallTrace.NONE);
    }
    @Override public String execute(String toolName,String argumentsJson,ToolCallTrace trace) {
        return tracedCall==null ? callFn.apply(toolName,argumentsJson) : tracedCall.call(toolName,argumentsJson,trace);
    }
}
