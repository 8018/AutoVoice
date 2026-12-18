package com.autovoice.server.skillmcp;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.autovoice.server.contracts.FunctionTool;

class McpSkillRegistryTest {

    @Test void safetyChecksDirectAndSnapshotRoutesWithoutTouchingChat() {
        var client = new FakePlatformClient(List.of(cfg("s")));
        try (var reg = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c), List.of(),
                (stage, value) -> {
                    if (value.contains("禁止") || value.contains("西湖"))
                        throw new com.autovoice.server.contracts.ContentSafetyPolicy.Blocked();
                })) {
            reg.refresh();
            var blocked = com.autovoice.server.contracts.ContentSafetyPolicy.Blocked.class;
            assertThrows(blocked, () -> reg.callTool("no_such_tool", "{\"query\":\"禁止\"}"));
            assertThrows(blocked, () -> reg.callTool("poi_search", "{}"));
            try (var snapshot = reg.requestTools("llm", List.of(), "").open(null, null)) {
                assertThrows(blocked, () -> snapshot.executor().execute("poi_search", "{}"));
            }
            assertThrows(McpToolException.class, () -> reg.callTool("chat", "no_such_tool", "禁止"));
        }
    }

    private static FakeMcpServer fake;
    private static String mcpUrl;

    @BeforeAll
    static void startFake() throws IOException {
        fake = new FakeMcpServer();
        mcpUrl = fake.url();
    }

    @AfterAll
    static void stopFake() throws IOException {
        fake.close();
    }

    /** 假平台配置：指向共享 FakeMcpServer；空 toolsJson = 全选（poi_search/route_plan 两个工具）。 */
    private static SkillConfig cfg(String id) {
        return new SkillConfig(id, id, "d", mcpUrl, "", "", "", true, 1L);
    }

    private static SkillConfig cfgWithOnly(String id, String enabledTool) {
        String tools = "[{\"name\":\"poi_search\",\"enabled\":"
                + ("poi_search".equals(enabledTool) ? "true" : "false")
                + "},{\"name\":\"route_plan\",\"enabled\":"
                + ("route_plan".equals(enabledTool) ? "true" : "false") + "}]";
        return new SkillConfig(id, id, "d", mcpUrl, "", "", tools, true, 1L);
    }

    /** 真会话：McpToolSession.connect 走完整 SDK 握手（对 FakeMcpServer，无真实 MCP）。 */
    private static McpToolSession session(SkillConfig cfg) {
        try {
            return McpToolSession.connect(cfg, 5_000);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void externalSkillsCannotShadowDialogueExitTools() throws Exception {
        try (FakeMcpServer custom = new FakeMcpServer()) {
            String url = custom.url();
            SkillConfig config = new SkillConfig("exit", "exit", "d", url, "", "", "", true, 1L);
            for (String name : List.of("exit_dialogue", "exit_chat")) {
                custom.extraToolNames = List.of(name);
                try (McpSkillRegistry reg = new McpSkillRegistry(
                        new FakePlatformClient(List.of(config)), new DirectToolInjector(),
                        new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
                    reg.refresh();
                    assertTrue(reg.enabledToolSpecs().isEmpty());
                    assertThrows(McpToolException.class, () -> reg.callTool(name, "{}"));
                }
            }
        }
    }

    @Test
    void refreshBuildsSnapshotFromEnabledSkills() throws Exception {
        FakePlatformClient client = new FakePlatformClient(
                List.of(cfgWithOnly("a", "poi_search"), cfgWithOnly("b", "route_plan")));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals(2, reg.enabledToolSpecs().size()); // 两个 skill，各拥有一个唯一工具
            assertEquals("找到 1 个结果：西湖", reg.callTool("poi_search", "{}")); // 路由到所属 session 执行
        }
    }

    @Test
    void isolatesBusinessAndChatSkillSchemasAndExecution() throws Exception {
        SkillConfig business = new SkillConfig("business", "business", "d", "llm", mcpUrl,
                "", "", "[{\"name\":\"poi_search\",\"enabled\":true},{\"name\":\"route_plan\",\"enabled\":false}]",
                true, 1L);
        SkillConfig chat = new SkillConfig("chat", "chat", "d", "chat", mcpUrl,
                "", "", "[{\"name\":\"poi_search\",\"enabled\":false},{\"name\":\"route_plan\",\"enabled\":true}]",
                true, 1L);
        FakePlatformClient client = new FakePlatformClient(List.of(business, chat));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), new ChatSystemPromptStore(), 60_000, 5_000,
                (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals(List.of("poi_search"),
                    reg.enabledToolSpecs().stream().map(FunctionTool::name).toList());
            assertEquals(List.of("route_plan"),
                    reg.enabledChatToolSpecs().stream().map(FunctionTool::name).toList());
            assertThrows(McpToolException.class,
                    () -> reg.callTool("chat", "poi_search", "{}"));
            assertEquals("找到 1 个结果：西湖", reg.callTool("chat", "route_plan", "{}"));
        }
    }

    @Test
    void sameToolNameCanExistInBothScopes() throws Exception {
        String onlyPoi = "[{\"name\":\"poi_search\",\"enabled\":true},"
                + "{\"name\":\"route_plan\",\"enabled\":false}]";
        SkillConfig business = new SkillConfig("business", "business", "d", "llm", mcpUrl,
                "", "", onlyPoi, true, 1L);
        SkillConfig chat = new SkillConfig("chat", "chat", "d", "chat", mcpUrl,
                "", "", onlyPoi, true, 1L);
        FakePlatformClient client = new FakePlatformClient(List.of(business, chat));

        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), new ChatSystemPromptStore(), 60_000, 5_000,
                (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals(List.of("poi_search"),
                    reg.enabledToolSpecs().stream().map(FunctionTool::name).toList());
            assertEquals(List.of("poi_search"),
                    reg.enabledChatToolSpecs().stream().map(FunctionTool::name).toList());
            assertEquals("找到 1 个结果：西湖", reg.callTool("llm", "poi_search", "{}"));
            assertEquals("找到 1 个结果：西湖", reg.callTool("chat", "poi_search", "{}"));
        }
    }

    @Test
    void duplicateToolRefreshKeepsPreviousSnapshot() throws Exception {
        AtomicInteger pulls = new AtomicInteger();
        FakePlatformClient client = new FakePlatformClient(null) {
            @Override
            public List<SkillConfig> fetchEnabled() {
                if (pulls.incrementAndGet() == 1) return List.of(cfg("stable"));
                return List.of(cfg("conflict-a"), cfg("conflict-b"));
            }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals(2, reg.enabledToolSpecs().size());
            reg.refresh();
            assertEquals(2, reg.enabledToolSpecs().size(), "冲突刷新不得替换上次成功快照");
            assertEquals("找到 1 个结果：西湖", reg.callTool("poi_search", "{}"));
        }
    }

    @Test
    void platformDownKeepsOldSnapshot() throws Exception {
        AtomicInteger pulls = new AtomicInteger();
        FakePlatformClient client = new FakePlatformClient(null) {
            @Override
            public List<SkillConfig> fetchEnabled() throws IOException {
                if (pulls.incrementAndGet() == 1) {
                    return List.of(cfg("a"));
                }
                throw new IOException("platform down");
            }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals(2, reg.enabledToolSpecs().size());
            reg.refresh(); // 平台挂了
            assertEquals(2, reg.enabledToolSpecs().size()); // 旧快照仍在
        }
    }

    @Test
    void failedSessionSkipsOnlyThatSkill() throws Exception {
        SkillConfig bad = cfg("bad");
        FakePlatformClient client = new FakePlatformClient(List.of(cfg("good"), bad));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> {
                    if ("bad".equals(c.id())) {
                        throw new IllegalStateException("mcp down");
                    }
                    return session(c);
                })) {
            reg.refresh();
            assertEquals(2, reg.enabledToolSpecs().size()); // 仅 good 的 2 个工具
        }
    }

    @Test
    void callToolUnknownNameThrows() throws Exception {
        FakePlatformClient client = new FakePlatformClient(List.of(cfg("a")));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertThrows(McpToolException.class, () -> reg.callTool("ghost", "{}"));
        }
    }

    @Test
    void selectorCanDiscoverAndExecuteRealTool() throws Exception {
        SkillConfig readOnly = new SkillConfig("a", "a", "d", mcpUrl, "", "", """
                [{"name":"poi_search","enabled":true,"readOnly":true,
                  "parallelSafe":true,"cacheSuccess":true},
                 {"name":"route_plan","enabled":true,"readOnly":true,
                  "parallelSafe":true,"cacheSuccess":true}]
                """, true, 1L);
        FakePlatformClient client = new FakePlatformClient(List.of(readOnly));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            String catalog = reg.callTool("mcp_tools_get", "{\"query\":\"poi_search\"}");
            assertTrue(catalog.contains("poi_search"));
            assertFalse(catalog.contains("route_plan"), "明确查询应只返回匹配工具 schema");

            String result = reg.callTool("mcp_tools_execute",
                    "{\"name\":\"poi_search\",\"arguments\":{}}");
            assertEquals("找到 1 个结果：西湖", result);
        }
    }

    @Test
    void selectorCannotBypassReadOnlyGateForUnknownTarget() throws Exception {
        FakePlatformClient client = new FakePlatformClient(List.of(cfg("a")));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            McpToolException error = assertThrows(McpToolException.class,
                    () -> reg.callTool("mcp_tools_execute",
                            "{\"name\":\"poi_search\",\"arguments\":{}}"));
            assertTrue(error.getMessage().contains("not approved read-only"));
        }
    }

    @Test
    void amapLowLevelSchemasAreReplacedByNavigationFacade() throws Exception {
        SkillConfig amap = new SkillConfig("amap-maps", "高德", "导航", mcpUrl,
                "", "", "", true, 1L);
        Map<String, FunctionTool> amapTools = new LinkedHashMap<>();
        String schema = "{\"type\":\"object\",\"properties\":{}}";
        amapTools.put("maps_text_search", new FunctionTool("maps_text_search", "搜索", schema));
        amapTools.put("maps_around_search", new FunctionTool("maps_around_search", "周边", schema));
        amapTools.put("maps_regeocode", new FunctionTool("maps_regeocode", "逆地理编码", schema));
        amapTools.put("maps_geo", new FunctionTool("maps_geo", "地理编码", schema));
        McpToolSession session = new McpToolSession(amap, null, amapTools);
        FakePlatformClient client = new FakePlatformClient(List.of(amap));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), new ChatSystemPromptStore(), 60_000, 5_000, (c, timeout) -> session, List.of(new com.autovoice.server.navigationcap.NavigationCapability(null,
                        com.autovoice.server.navigationcap.NavigationSearchPolicy.DEFAULT)))) {
            reg.refresh();
            assertEquals(List.of("resolve_navigation"),
                    reg.enabledToolSpecs().stream().map(FunctionTool::name).toList());
        }
    }

    @Test
    void chatScopedAmapDoesNotCreateBusinessNavigationFacade() throws Exception {
        SkillConfig amap = new SkillConfig("amap-maps", "高德", "导航", "chat", mcpUrl,
                "", "", "", true, 1L);
        Map<String, FunctionTool> amapTools = new LinkedHashMap<>();
        String schema = "{\"type\":\"object\",\"properties\":{}}";
        amapTools.put("maps_text_search", new FunctionTool("maps_text_search", "搜索", schema));
        amapTools.put("maps_around_search", new FunctionTool("maps_around_search", "周边", schema));
        amapTools.put("maps_regeocode", new FunctionTool("maps_regeocode", "逆地理编码", schema));
        amapTools.put("maps_geo", new FunctionTool("maps_geo", "地理编码", schema));
        McpToolSession session = new McpToolSession(amap, null, amapTools);
        FakePlatformClient client = new FakePlatformClient(List.of(amap));

        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), new ChatSystemPromptStore(), 60_000, 5_000,
                (c, timeout) -> session, List.of(new com.autovoice.server.navigationcap.NavigationCapability(null,
                        com.autovoice.server.navigationcap.NavigationSearchPolicy.DEFAULT)))) {
            reg.refresh();
            assertTrue(reg.enabledToolSpecs().isEmpty());
            assertEquals(List.of("maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo"),
                    reg.enabledChatToolSpecs().stream().map(FunctionTool::name).toList());
        }
    }

    @Test
    void unexpectedRuntimeExceptionDoesNotPropagate() throws Exception {
        // 未预期 RuntimeException 穿透 refresh 会让 scheduleWithFixedDelay 静默取消轮询：
        // 顶层守卫必须吞掉（仅 warn）
        FakePlatformClient client = new FakePlatformClient(null) {
            @Override
            public List<SkillConfig> fetchEnabled() throws IOException {
                throw new IllegalStateException("boom");
            }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                new SystemPromptStore(), 60_000, 5_000, (c, timeout) -> session(c))) {
            assertDoesNotThrow(reg::refresh);
            assertEquals(0, reg.enabledToolSpecs().size()); // 空快照继续服务
        }
    }

    @Test
    void refreshPullsSystemPrompt() throws Exception {
        SystemPromptStore store = new SystemPromptStore();
        FakePlatformClient client = new FakePlatformClient(List.of()) {
            @Override public String fetchSystemPrompt() { return "你是助手"; }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                store, 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals("你是助手", store.get());
        }
    }

    @Test
    void refreshPullsChatPromptIntoIndependentStore() throws Exception {
        SystemPromptStore business = new SystemPromptStore();
        ChatSystemPromptStore chat = new ChatSystemPromptStore();
        FakePlatformClient client = new FakePlatformClient(List.of()) {
            @Override public String fetchSystemPrompt() { return "业务提示词"; }
            @Override public String fetchChatSystemPrompt() { return "闲聊提示词"; }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                business, chat, 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals("业务提示词", business.get());
            assertEquals("闲聊提示词", chat.get());
        }
    }

    @Test
    void leasedSnapshotDefersRetirementUntilRelease() throws Exception {
        SystemPromptStore store = new SystemPromptStore();
        java.util.List<McpToolSession> created = new java.util.ArrayList<>();
        FakePlatformClient client = new FakePlatformClient(List.of(cfg("skill-a")));
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new SelectorToolInjector(),
                store, 60_000, 5_000, (c, timeout) -> {
                    McpToolSession session = session(c);
                    created.add(session);
                    return session;
                })) {
            reg.refresh();
            McpToolSession first = created.get(0);
            AutoCloseable lease = reg.lease(); // 模拟一个请求正在使用本版本

            reg.refresh(); // 新版本发布;旧连接有租约 → 延迟退役
            assertFalse(first.isClosed(), "有租约时旧连接不得立即关闭");

            lease.close(); // 请求结束
            long deadline = System.currentTimeMillis() + 2_000;
            while (!first.isClosed() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(first.isClosed(), "租约释放后旧连接应退役");
        }
    }

    @Test
    void refreshPublishesSnapshotAtomicallyWithMonotonicVersion() throws Exception {
        SystemPromptStore store = new SystemPromptStore();
        FakePlatformClient client = new FakePlatformClient(List.of()) {
            @Override public String fetchSystemPrompt() { return "新提示词"; }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                store, 60_000, 5_000, (c, timeout) -> session(c))) {
            long before = reg.currentSnapshot().version();
            reg.refresh();
            RegistrySnapshot after = reg.currentSnapshot();

            assertTrue(after.version() > before, "刷新必须推进版本(单调递增)");
            assertEquals("新提示词", after.systemPrompt(), "prompt 与连接同属一个快照版本");
            assertEquals("新提示词", store.get());
            // 同一快照内的连接与 prompt 一致:不会出现"旧 schema 配新 prompt"
            assertEquals(after.sessions().size(), reg.currentSnapshot().sessions().size());
        }
    }

    @Test
    void fetchPromptFailureKeepsPrevious() throws Exception {
        SystemPromptStore store = new SystemPromptStore();
        store.set("旧值");
        FakePlatformClient client = new FakePlatformClient(List.of()) {
            @Override public String fetchSystemPrompt() { return null; } // 拉取失败
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                store, 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals("旧值", store.get());
        }
    }

    @Test
    void platformDownKeepsPrompt() throws Exception {
        SystemPromptStore store = new SystemPromptStore();
        store.set("旧值");
        FakePlatformClient client = new FakePlatformClient(null) {
            @Override public List<SkillConfig> fetchEnabled() throws IOException {
                throw new IOException("down");
            }
        };
        try (McpSkillRegistry reg = new McpSkillRegistry(client, new DirectToolInjector(),
                store, 60_000, 5_000, (c, timeout) -> session(c))) {
            reg.refresh();
            assertEquals("旧值", store.get());
        }
    }

    private static class FakePlatformClient extends SkillPlatformClient {
        private final List<SkillConfig> configs;

        FakePlatformClient(List<SkillConfig> configs) {
            // Legacy test fixture supplies the entire tool list locally. No remote platform.
            super(new okhttp3.OkHttpClient(), "", "");
            this.configs = configs;
        }

        @Override
        public List<SkillConfig> fetchEnabled() throws IOException {
            return configs;
        }
    }
}
