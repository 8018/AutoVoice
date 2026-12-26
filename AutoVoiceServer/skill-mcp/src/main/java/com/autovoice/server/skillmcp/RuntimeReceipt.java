package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.ArrayList;
import java.util.Map;

/** Build an attestation from one immutable publication, without looking up live connections. */
public final class RuntimeReceipt {
    private RuntimeReceipt() {}

    static McpSkillRegistry.RuntimeState describe(long version, long createdAt, String status, String prompt,
            java.util.List<McpSkillRegistry.InstalledSource> installed, java.util.List<ToolCapability> capabilities,
            Map<String, ToolCapability.Binding> bound, PlatformConfig platform) {
        var sources = new ArrayList<RuntimeManifest.Source>();
        var chatSources = new ArrayList<RuntimeManifest.Source>();
        var bindings = new ArrayList<RuntimeManifest.Binding>();
        for (var source : installed) {
            if ("chat".equals(source.scope())) {
                chatSources.add(new RuntimeManifest.Source(source.id(), source.revision(), source.scope(),
                        source.declarations(), source.tools(), source.connected()));
                continue;
            }
            var features = new java.util.TreeSet<String>();
            for (var capability : capabilities) {
                if (!capability.accepts(source.id(),source.scope(),source.declarations())) continue;
                var binding = bound.get(capability.name());
                if (binding != null) features.addAll(binding.features());
                var missing = capability.descriptor().missingTools(source.tools().stream().map(FunctionTool::name).toList());
                boolean ready = binding != null && binding.tool().isPresent();
                bindings.add(new RuntimeManifest.Binding(source.id(),source.scope(),capability.name(),
                        capability.toolName(),ready ? "active" : "missing_tools",missing,
                        binding == null ? java.util.List.of() : java.util.List.copyOf(binding.internalTools())));
            }
            var sortedTools = source.tools().stream().sorted(java.util.Comparator.comparing(FunctionTool::name)).toList();
            sources.add(new RuntimeManifest.Source(source.id(),source.revision(),source.scope(),source.declarations(),
                    sortedTools,source.connected(),java.util.List.copyOf(features),source.kind()));
        }
        chatSources.sort(java.util.Comparator.comparing(RuntimeManifest.Source::id));
        sources.sort(java.util.Comparator.comparing(RuntimeManifest.Source::id));
        return new McpSkillRegistry.RuntimeState(version, createdAt, status, prompt, sources, chatSources,
                capabilities.stream().map(ToolCapability::descriptor).toList(), bindings, platform);
    }

    public static RuntimeManifest from(McpSkillRegistry.RuntimeState state, String instance, String build,
                                       String provider, Map<String, Integer> policy, String model) {
        var platform = state.platform();
        String prompt = platform.managed() ? platform.businessPrompt() : state.systemPrompt();
        return RuntimeManifest.create(instance,build,state.version(),state.createdAtMs(),state.status(),
                        prompt, platform.managed() ? platform.chatPrompt() : "",
                        state.sources(), state.chatSources(), platform.skills(), platform.routes(), platform.grants(),
                        state.capabilities(),
                        state.bindings(),provider,policy,model,
                        platform.releaseSeq(), platform.releaseId());
    }
}
