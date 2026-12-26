package com.autovoice.server.app;

import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.ToolInjector;
import com.autovoice.server.skillmcp.ToolInjectors;
import java.util.List;

/** Keep production and isolated evaluation on one business-tool policy. */
public final class BusinessToolAssembly {
    private BusinessToolAssembly() {}

    public static ToolProvider businessTools(McpSkillRegistry registry) {
        return registry.requestTools("llm", DeepSeekLlmProvider.defaultTools(), "");
    }

    public static ToolInjector dynamicInjector() {
        return all -> ToolInjectors.forCount(all.size()).inject(all);
    }

    public static List<ToolCapability> capabilities(NavigationCapability.PlaceSearch search, NavigationSearchPolicy policy) {
        return capabilities(new NavigationCapability(search, policy));
    }

    public static List<ToolCapability> capabilities(NavigationCapability navigation) {
        return List.of(navigation);
    }
}
