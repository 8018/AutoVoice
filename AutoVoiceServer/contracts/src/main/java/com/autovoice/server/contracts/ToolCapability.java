package com.autovoice.server.contracts;

import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Trusted application extension, bound once per source and snapshot. */
public interface ToolCapability {
    String name();
    String toolName();
    boolean accepts(String id, String scope, java.util.List<String> declarations);
    Binding bind(String endpoint, Map<String, FunctionTool> tools, BiFunction<String,String,String> source);

    interface Binding {
        /** A service may remain available when its model tool cannot be assembled. */
        java.util.Optional<FunctionTool> tool();
        Set<String> internalTools();
        String execute(String arguments, NavigationTrace trace);
    }
}
