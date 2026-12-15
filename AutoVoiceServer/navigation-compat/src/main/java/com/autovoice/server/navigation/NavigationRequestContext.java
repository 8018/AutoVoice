package com.autovoice.server.navigation;

import com.autovoice.server.agentloop.AgentToolResult;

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
        return bind(tool, arguments, context, null);
    }

    public static String bind(String tool, String arguments, SessionContext context, String transcript) {
        boolean selector = "mcp_tools_execute".equals(tool);
        if (!selector && !NavigationCandidateReplies.RESOLVE_TOOL.equals(tool)) return arguments;
        try {
            if (!(JSON.readTree(arguments) instanceof ObjectNode root)) {
                throw new IllegalArgumentException("navigation arguments must be an object");
            }
            if (selector && !NavigationCandidateReplies.RESOLVE_TOOL.equals(root.path("name").asText())) return arguments;
            ObjectNode args = root;
            if (selector) {
                if (!(root.path("arguments") instanceof ObjectNode nested))
                    throw new IllegalArgumentException("navigation arguments must be an object");
                args = nested;
            }
            if (transcript != null) retainSpokenCities(args, transcript);
            args.remove("location");
            args.remove("locationReferenceCity");
            String location = com.autovoice.server.contracts.RequestLocation.nearbyLocation(context);
            if (location != null) args.put("location", location);
            var reference = com.autovoice.server.contracts.RequestLocation.from(context);
            String city = reference == null ? null : reference.referenceCity(
                    com.autovoice.server.contracts.RequestLocation.now(context));
            // Keep reference separate from explicit city: the facade parses destination city first.
            if (city != null && !city.isBlank()) args.put("locationReferenceCity", city);
            return JSON.writeValueAsString(root);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("invalid navigation arguments", e);
        }
    }

    private static void retainSpokenCities(ObjectNode args, String transcript) {
        String supplied = args.path("city").asText("").strip();
        if (!supplied.isBlank() && !transcript.contains(supplied.replaceFirst("市$", ""))) args.remove("city");
        if (!(args.path("destinations") instanceof com.fasterxml.jackson.databind.node.ArrayNode stops)) return;
        for (int i = 0; i < stops.size(); i++) {
            String stop = stops.get(i).asText("");
            var prefix = com.autovoice.server.contracts.NavigationCity.PREFIX.matcher(stop);
            if (!prefix.matches()) continue;
            for (int group = 1; group <= prefix.groupCount(); group += 2) {
                String city = prefix.group(group);
                if (city == null) continue;
                if (!transcript.contains(city.replaceFirst("市$", "")))
                    stops.set(i, JSON.getNodeFactory().textNode(prefix.group(group + 1)));
                break;
            }
        }
    }
}
