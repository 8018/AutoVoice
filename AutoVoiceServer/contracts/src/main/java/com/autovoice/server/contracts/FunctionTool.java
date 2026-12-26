package com.autovoice.server.contracts;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * OpenAI 兼容 function calling 工具定义（tool schema 的"可执行形式"）。
 * parametersJson 是 tools 数组中 parameters 对象的 JSON 文本。
 */
public record FunctionTool(String name, String description, String parametersJson, ToolExecutionTraits executionTraits) {
    public FunctionTool(String name, String description, String parametersJson) {
        this(name, description, parametersJson, ToolExecutionTraits.UNKNOWN);
    }
    public FunctionTool {
        if (executionTraits == null) executionTraits = ToolExecutionTraits.UNKNOWN;
    }

    /** A declaration of an application-installed capability. No executable configuration. */
    public record CapabilityDescriptor(String name, String displayName, String version, String scope,
            String toolName, List<String> requiredAll, List<String> requiredAny, List<String> optional,
            boolean alwaysDirect, List<String> legacySourceIds) {
        public CapabilityDescriptor {
            requiredAll = List.copyOf(requiredAll);
            requiredAny = List.copyOf(requiredAny);
            optional = List.copyOf(optional);
            legacySourceIds = List.copyOf(legacySourceIds);
        }

        public List<String> missingTools(Collection<String> tools) {
            var missing = new ArrayList<>(requiredAll);
            missing.removeAll(tools);
            if (!requiredAny.isEmpty() && requiredAny.stream().noneMatch(tools::contains)) missing.addAll(requiredAny);
            return List.copyOf(missing);
        }

        public boolean accepts(String id, String sourceScope, List<String> declarations) {
            return scope.equals(sourceScope) && (declarations == null
                    ? legacySourceIds.contains(id) : declarations.contains(name));
        }
    }
}
