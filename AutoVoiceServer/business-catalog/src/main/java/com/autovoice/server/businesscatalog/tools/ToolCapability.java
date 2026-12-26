package com.autovoice.server.businesscatalog.tools;

import com.autovoice.server.contracts.FunctionTool.CapabilityDescriptor;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.ToolCallTrace;

import java.util.Map;
import java.util.Set;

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
    interface Invocation {
        String ATTR = "toolInvocation";
        static Invocation from(SessionContext context) {
            return context != null && context.attrs().get(ATTR) instanceof Invocation i ? i : null;
        }
        /** Server-side routing hint for a negotiated, read-only place lookup. */
        default java.util.Optional<String> requestedSystemTool() { return java.util.Optional.empty(); }
        String arguments(String name, String raw);
        String execute(Binding binding, long sourceVersion, String arguments, ToolCallTrace trace);
        java.util.Optional<Reply> terminal();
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
