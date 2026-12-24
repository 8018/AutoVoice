package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ReadOnlyToolPolicyTest {
    private static SkillRecord record(String id, String scope, String mcpUrl, String toolsJson, boolean enabled) {
        return new SkillRecord(id, id, "", scope, mcpUrl, "", "", toolsJson, enabled, 1L, List.of());
    }

    @Test void defaultPrefixesApproveBuiltinsAndAmapReadOnlyTools() throws Exception {
        String amapTools = "[{\"name\":\"maps_weather\",\"enabled\":true,\"readOnly\":true},"
                + "{\"name\":\"maps_around_search\",\"enabled\":true,\"readOnly\":true},"
                + "{\"name\":\"maps_write\",\"enabled\":true,\"readOnly\":false},"
                + "{\"name\":\"maps_commit\",\"enabled\":true,\"readOnly\":true,\"approvedOperation\":true}]";
        var amap = record("amap-maps", "llm", "https://mcp.amap.com/mcp?key=test", amapTools, true);
        assertTrue(ReadOnlyToolPolicy.approved(amap, "maps_weather"));
        assertTrue(ReadOnlyToolPolicy.approved(amap, "maps_around_search"));
        assertFalse(ReadOnlyToolPolicy.approved(amap, "maps_write"));
        assertFalse(ReadOnlyToolPolicy.approved(amap, "maps_commit"));

        var web = record("builtin-web-search", "llm", "http://127.0.0.1:8093/mcp/web-search",
                "[{\"name\":\"web_search\",\"enabled\":true,\"readOnly\":true}]", true);
        assertTrue(ReadOnlyToolPolicy.approved(web, "web_search"));
    }

    @Test void customPrefixesAllowNewAmapEndpointsAndBlockBypassAttempts() throws Exception {
        var policy = new ReadOnlyToolPolicy(null, null, "tok",
                "https://mcp.amap.com/mcp, https://mcp.amap.com/rest/amap_car/");
        String rideTools = "[{\"name\":\"query_orders\",\"enabled\":true,\"readOnly\":true}]";
        var ride = record("amap-ride", "llm", "https://mcp.amap.com/rest/amap_car/dev/mcp?key=k", rideTools, true);
        assertTrue(policy.isApproved(ride, "query_orders"));

        // Bypass attempts must fail closed.
        var evilHost = record("evil", "llm", "https://mcp.amap.com.evil.com/mcp?key=k", rideTools, true);
        var withFragment = record("frag", "llm", "https://mcp.amap.com/mcp#frag", rideTools, true);
        var withUserInfo = record("user", "llm", "https://user:pass@mcp.amap.com/mcp", rideTools, true);
        var disabled = record("off", "llm", "https://mcp.amap.com/mcp", rideTools, false);
        var chatScope = record("chat", "chat", "https://mcp.amap.com/mcp", rideTools, true);
        var wrongPath = record("other", "llm", "https://mcp.amap.com/mcp2", rideTools, true);

        for (var bad : List.of(evilHost, withFragment, withUserInfo, disabled, chatScope, wrongPath)) {
            assertFalse(policy.isApproved(bad, "query_orders"), bad.id());
        }
    }
}
