package com.autovoice.server.skillmanager;

/** discover 返回的工具信息（供界面勾选）。 */
public record ToolInfo(String name, String description, java.util.Map<String, Object> inputSchema) {
    public ToolInfo(String name, String description) {
        this(name, description, java.util.Map.of("type", "object"));
    }
}
