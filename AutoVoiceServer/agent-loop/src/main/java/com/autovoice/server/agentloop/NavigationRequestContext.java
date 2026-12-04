package com.autovoice.server.agentloop;

import com.autovoice.server.contracts.SessionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Bind navigation to the request's device fix, never to coordinates invented by the model. */
public final class NavigationRequestContext {
    private static final ObjectMapper JSON = new ObjectMapper();
    private NavigationRequestContext() { }

    public static boolean requiresResolution(String tool,
            java.util.List<com.autovoice.server.contracts.FunctionTool> enabled) {
        return "navigate".equals(tool) && enabled.stream()
                .anyMatch(t -> NavigationCandidateReplies.RESOLVE_TOOL.equals(t.name()));
    }

    public static String bind(String tool, String arguments, SessionContext context) {
        if (!NavigationCandidateReplies.RESOLVE_TOOL.equals(tool)) return arguments;
        try {
            if (!(JSON.readTree(arguments) instanceof ObjectNode args)) {
                throw new IllegalArgumentException("navigation arguments must be an object");
            }
            args.remove("location");
            args.remove("locationReferenceCity");
            String location = com.autovoice.server.contracts.RequestLocation.nearbyLocation(context);
            if (location != null) args.put("location", location);
            var reference = com.autovoice.server.contracts.RequestLocation.from(context);
            String city = reference == null ? null : reference.referenceCity(System.currentTimeMillis());
            // Keep reference separate from explicit city: the facade parses destination city first.
            if (city != null && !city.isBlank()) args.put("locationReferenceCity", city);
            return JSON.writeValueAsString(args);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("invalid navigation arguments", e);
        }
    }
}
