package com.autovoice.server.app;

import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.ToolInjector;
import com.autovoice.server.skillmcp.ToolInjectors;
import com.autovoice.server.skillmcp.ReadPolicy;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** Keep production and isolated evaluation on one business-tool policy. */
public final class BusinessToolAssembly {
    private BusinessToolAssembly() {}

    public static ToolProvider businessTools(McpSkillRegistry registry) {
        return registry.requestTools("llm", DeepSeekLlmProvider.defaultTools(), "");
    }

    /** Only server settings can approve a live parser and its exact source/tool revisions. */
    public record ReadSettings(String verification, boolean independentReads, boolean weekdayCondition,
                               Set<ReadPolicy.Source> approved) {
        private static final Set<ReadPolicy.Source> DAY_NIGHT_FORECASTS = Set.of(
                new ReadPolicy.Source("amap-maps", 1, "maps_weather", 1));
        public static final ReadSettings OFF = new ReadSettings("off", false, false, Set.of());

        public ReadSettings {
            approved = Set.copyOf(approved);
        }

        public static ReadSettings from(Environment env) {
            return new ReadSettings(env.getProperty("react.verification", "off"),
                    env.getProperty("react.independent-reads", Boolean.class, false),
                    env.getProperty("react.weekday-condition", Boolean.class, false),
                    Binder.get(env).bind("react.approved", Bindable.setOf(ReadPolicy.Source.class)).orElse(Set.of()));
        }

        public ReadPolicy policy(Clock clock, boolean replay) {
            return replay && approved.isEmpty() ? ReadPolicy.replay(verification, independentReads, weekdayCondition, clock)
                    : new ReadPolicy(verification, independentReads, weekdayCondition, clock, approved, DAY_NIGHT_FORECASTS);
        }
    }

    public static ToolProvider businessTools(McpSkillRegistry registry, ReadPolicy policy) {
        return registry.requestTools("llm", DeepSeekLlmProvider.defaultTools(), "", "", policy);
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
