package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class NavigationCapabilityDescriptorTest {
    private final NavigationCapability navigation =
            new NavigationCapability(null, NavigationSearchPolicy.DEFAULT, ignored -> null);

    @Test void customIdAndLegacyDeclarations() {
        assertTrue(navigation.accepts("custom", "llm", List.of("navigation")));
        assertFalse(navigation.accepts("custom", "llm", null));
        assertTrue(navigation.accepts("amap-maps", "llm", null));
        assertFalse(navigation.accepts("amap-maps", "llm", List.of()));
        assertFalse(navigation.accepts("amap-maps", "chat", null));
        assertFalse(navigation.accepts("custom", "chat", List.of("navigation")));
    }

    @Test void missingToolsExplainBinding() {
        var descriptor = navigation.descriptor();
        assertEquals(List.of("maps_geo"), descriptor.missingTools(List.of("maps_text_search")));
        assertEquals(List.of("maps_text_search", "maps_around_search"), descriptor.missingTools(List.of("maps_geo")));
        assertEquals(List.of("maps_search_detail", "maps_regeocode"), descriptor.optional());
        for (String search : List.of("maps_text_search", "maps_around_search")) {
            var tools = Map.of("maps_geo", new FunctionTool("maps_geo", "", "{}"),
                    search, new FunctionTool(search, "", "{}"));
            var bound = navigation.bind("", tools, (name, args, gate) -> fail("must not call a source during binding"));
            assertEquals(List.of(), descriptor.missingTools(tools.keySet()));
            assertEquals("resolve_navigation", bound.tool().orElseThrow().name());
            assertTrue(bound.alwaysDirect());
            assertEquals(Set.of("maps_geo", "maps_text_search", "maps_around_search", "maps_search_detail",
                    "maps_regeocode"), bound.internalTools());
        }
        assertTrue(navigation.bind("", Map.of("maps_geo", new FunctionTool("maps_geo", "", "{}")),
                (name, args, gate) -> fail()).tool().isEmpty());
    }
}
