package com.autovoice.server.skillmcp;

import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Tool catalog projection and mcp_tools_get search helpers extracted from McpSkillRegistry. */
final class McpToolSearchSupport {
    private static final int SELECTOR_RESULT_LIMIT = 8;

    private McpToolSearchSupport() {}

    static String searchTools(
            ObjectMapper json,
            List<FunctionTool> all,
            String argumentsJson) {
        try {
            String query = json.readTree(argumentsJson).path("query").asText("").toLowerCase();
            List<FunctionTool> matched = all.stream()
                    .filter(tool -> query.isBlank()
                            || query.contains(tool.name().toLowerCase())
                            || containsQueryTerm(query, tool.description().toLowerCase()))
                    .limit(SELECTOR_RESULT_LIMIT)
                    .map(ToolSchemaCompactor::compact)
                    .toList();
            if (matched.isEmpty()) {
                matched = all.stream().limit(SELECTOR_RESULT_LIMIT)
                        .map(ToolSchemaCompactor::compact).toList();
            }
            List<Map<String, Object>> result = matched.stream().map(tool -> Map.<String, Object>of(
                    "name", tool.name(),
                    "description", tool.description(),
                    "parameters", parseJson(json, tool.parametersJson()))).toList();
            return json.writeValueAsString(result);
        } catch (Exception e) {
            throw new McpToolException("invalid mcp_tools_get arguments: " + e.getMessage());
        }
    }

    static List<FunctionTool> rawToolSpecs(
            RegistrySnapshot current,
            String scope,
            Set<String> allowed,
            BiFunction<RegistrySnapshot, String, Map<String, FunctionTool>> availableTools) {
        List<FunctionTool> all = new ArrayList<>();
        if (current.managed() && "llm".equals(scope) && !current.platform().skills().isEmpty()) {
            // Managed business requests expose only declared, verified, authorized tools.
            var available = availableTools.apply(current, scope);
            Set<String> seen = new LinkedHashSet<>();
            for (var entry : available.entrySet()) {
                if (allowed != null && !allowed.contains(entry.getKey())) continue;
                String name = entry.getValue().name();
                if (!seen.add(name)) continue;
                all.add(entry.getValue());
            }
            if (allowed == null) {
                // System routes keep capability facades, but never undeclared MCP tools.
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect())
                        binding.tool().ifPresent(all::add);
                });
            }
            return all;
        }
        if (current.managed() && "chat".equals(scope)) {
            var available = availableTools.apply(current, scope);
            Set<String> seen = new LinkedHashSet<>();
            for (var entry : available.entrySet()) {
                if (allowed != null && !allowed.contains(entry.getKey())) continue;
                if (seen.add(entry.getValue().name())) all.add(entry.getValue());
            }
            current.bindings().forEach((key, binding) -> {
                if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect())
                    binding.tool().filter(tool -> seen.add(tool.name())).ifPresent(all::add);
            });
            return all;
        }
        for (var session : current.sessions().values()) {
            if (!scope.equals(session.scope())) continue;
            for (var tool : session.tools().values()) {
                if (current.toolOwners().get(ownerKey(scope, tool.name())) == session) all.add(tool);
            }
        }
        current.bindings().forEach((key, binding) -> {
            if (key.startsWith(ownerKey(scope, ""))) binding.tool().ifPresent(all::add);
        });
        return all;
    }

    private static boolean containsQueryTerm(String query, String description) {
        for (String term : query.split("[\\s,，。！？?]+")) {
            if (term.length() >= 2 && description.contains(term)) return true;
        }
        return false;
    }

    private static Object parseJson(ObjectMapper json, String raw) {
        try {
            return json.readTree(raw);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String ownerKey(String scope, String toolName) {
        return scope + "\u0000" + toolName;
    }
}
