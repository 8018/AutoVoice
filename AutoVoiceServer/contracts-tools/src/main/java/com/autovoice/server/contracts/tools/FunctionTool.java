package com.autovoice.server.contracts.tools;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;

import java.util.Map;
import java.util.Set;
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

    /** Trusted application extension, bound once per source and snapshot. */
    public interface ToolCapability {
        CapabilityDescriptor descriptor();
        String name();
        String toolName();
        boolean accepts(String id, String scope, java.util.List<String> declarations);
        @FunctionalInterface
        interface Source {
            String call(String name, String arguments, StageGate gate);
        }

        Binding bind(String endpoint, Map<String, FunctionTool> tools, Source source);

        /** Invoked only after normal tool lookup, scope checks and acquisition of a snapshot lease. */
        interface Invocation extends SessionContext.Attribute {
            String ATTR = "toolInvocation";
            static Invocation from(SessionContext context) {
                return context != null && context.attrs().get(ATTR) instanceof Invocation i ? i : null;
            }
            /** Server-side routing hint for a negotiated, read-only place lookup. */
            default java.util.Optional<String> requestedSystemTool() { return java.util.Optional.empty(); }
            String arguments(String name, String raw);
            String execute(Binding binding, long sourceVersion, String arguments, ToolCallTrace trace);
        }

        interface Binding {
            /** A service may remain available when its model tool cannot be assembled. */
            java.util.Optional<FunctionTool> tool();
            Set<String> internalTools();
            /** Stable identifiers for optional services provided by this source, never secrets or endpoints. */
            default Set<String> features() { return Set.of(); }
            /** Keep this binding in the top-level request even when discovery uses a selector. */
            default boolean alwaysDirect() { return false; }
            /** Trusted application policy, including when a declared binding is unavailable. */
            default Set<String> suppressedBuiltins() { return Set.of(); }
            String execute(String arguments, ToolCallTrace trace);
        }
    }
}
