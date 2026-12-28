package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.AttemptTicket;
import com.autovoice.server.contracts.cost.CostLedger;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.tools.FunctionTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import com.autovoice.server.agentloop.ReadTurn.FailureKind;
import java.util.Map;

class McpToolSessionTest {

    @Test void onlyTypedTimeoutIsRetryable() {
        assertEquals(FailureKind.UNKNOWN.name(), new McpToolException("timeout").kind());
        assertEquals(FailureKind.UNKNOWN, McpToolSession.failureKind(new RuntimeException("timeout 503")));
        assertEquals(FailureKind.TRANSIENT, McpToolSession.failureKind(
                new RuntimeException(new java.net.http.HttpTimeoutException("redacted"))));
        assertEquals(FailureKind.TRANSIENT, McpToolSession.failureKind(
                new RuntimeException(new java.net.SocketTimeoutException())));
        assertEquals(FailureKind.DENIED, McpToolSession.failureKind(
                new McpToolException("denied",null,FailureKind.DENIED)));
        assertThrows(StageGate.Revoked.class, () -> McpToolSession.failureKind(
                new RuntimeException(new StageGate.Revoked())));
        assertThrows(com.autovoice.server.contracts.ContentSafetyPolicy.Blocked.class,
                () -> McpToolSession.failureKind(new RuntimeException(
                        new com.autovoice.server.contracts.ContentSafetyPolicy.Blocked())));
    }

    @Test void interruptionCannotBecomeARecoverableToolError() {
        try {
            assertThrows(java.util.concurrent.CancellationException.class, () ->
                    McpToolSession.failureKind(new RuntimeException(new InterruptedException())));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void successfulMcpAttemptSettlesOneEstimatedCall() throws Exception {
        var receipts = new java.util.ArrayList<CostLedger.Amount>();
        var gate = new StageGate() {
            public boolean tryStart() { return true; }
            public AttemptTicket reserve(AttemptTicket.Reservation reservation) {
                var quote = (CostLedger.Quote) reservation;
                assertEquals(new CostLedger.Quote(CostLedger.Service.MCP, 50_000_000, 1), quote);
                return amount -> receipts.add((CostLedger.Amount) amount);
            }
        };
        try (var fake = new FakeMcpServer();
             var session = McpToolSession.connect(new SkillConfig("a", "b", "c", fake.url(), "", "", "", true, 1L), 5000)) {
            session.callTool("poi_search", "{}", gate);
            assertEquals(1, fake.callCount.get());
            assertEquals(java.util.List.of(new CostLedger.Amount(50_000_000,0,0,0,0,0,1)), receipts);
        }
    }


    @Test
    void validatesArgumentsBeforeChargingAndRejectsUnpaidToolCalls() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var gate = new com.autovoice.server.contracts.StageGate() {
            public boolean tryStart() { return true; }
            public boolean tryPaidStart() { return attempts.incrementAndGet() == 1; }
        };
        try (var fake = new FakeMcpServer();
             var session = McpToolSession.connect(new SkillConfig("a", "b", "c", fake.url(), "", "", "", true, 1L), 5000)) {
            assertEquals(FailureKind.INVALID_ARGUMENT.name(),
                    assertThrows(McpToolException.class, () -> session.callTool("poi_search", "[1]", gate)).kind());
            assertEquals(0, attempts.get());
            session.callTool("poi_search", "{}", gate);
            assertThrows(com.autovoice.server.contracts.StageGate.Revoked.class,
                    () -> session.callTool("poi_search", "{}", gate));
            assertEquals(2, attempts.get());
            assertEquals(1, fake.callCount.get());
        }
    }

    @Test
    void connectsListsFiltersAndCalls() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer()) {
            SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                    fake.url(), "", "",
                    "[{\"name\":\"poi_search\",\"enabled\":true},{\"name\":\"route_plan\",\"enabled\":false}]",
                    true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                assertEquals("amap-maps", s.skillId());
                Map<String, FunctionTool> tools = s.tools();
                assertTrue(tools.containsKey("poi_search"));
                assertFalse(tools.containsKey("route_plan")); // 勾选过滤
                assertEquals("找到 1 个结果：西湖", s.callTool("poi_search", "{\"query\":\"西湖\"}"));
                assertEquals(1, fake.callCount.get());
            }
        }
    }

    @Test
    void emptyToolsJsonMeansAllEnabled() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer()) {
            SkillConfig cfg = new SkillConfig("a", "b", "c", fake.url(), "", "",
                    "", true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                assertEquals(2, s.tools().size()); // 空勾选清单 = 全选
            }
        }
    }

    @Test
    void nonEmptyToolsJsonDisablesToolsOmittedByPlatformSelection() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer()) {
            SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                    fake.url(), "", "",
                    "[{\"name\":\"poi_search\",\"enabled\":true}]",
                    true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                assertEquals(java.util.Set.of("poi_search"), s.tools().keySet(),
                        "平台只返回已勾选项时，未列出的 MCP 工具不能被静默重新启用");
            }
        }
    }

    @Test
    void listToolsFailureClosesSessionAndThrowsIOException() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer(true)) {
            SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                    fake.url(), "", "", "", true, 1L);
            IOException ex = assertThrows(IOException.class,
                    () -> McpToolSession.connect(cfg, 5000));
            assertTrue(ex.getMessage().contains("list_tools"),
                    "message should mention list_tools: " + ex.getMessage());
            assertEquals(1, fake.deleteCount.get()); // 失败路径会关闭会话（DELETE 到达假服务器）
        }
    }

    @Test
    void authHeaderInjectedOnEveryRequest() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer()) {
            SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                    fake.url(), "x-api-key", "secret-1", "", true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                assertEquals(2, s.tools().size()); // 空勾选清单 = 全选，握手成功
                assertNotNull(fake.lastRequest, "应捕获到 POST 请求");
                assertEquals("secret-1", fake.lastRequest.getHeader("x-api-key"),
                        "认证头应注入到每个请求");
            }
        }
    }

    @Test
    void toolCallErrorThrowsMcpToolException() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer(false, true)) {
            SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                    fake.url(), "", "", "", true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                McpToolException ex = assertThrows(McpToolException.class,
                        () -> s.callTool("poi_search", "{\"query\":\"西湖\"}"));
                assertEquals(FailureKind.UNKNOWN.name(), ex.kind());
                assertTrue(ex.getMessage().contains("poi_search"),
                        "message should mention tool name: " + ex.getMessage());
                assertEquals(1, fake.callCount.get());
            }
        }
    }

    @Test
    void preservesCustomSubpathEndpoint() throws Exception {
        try (FakeMcpServer fake = new FakeMcpServer()) {
            String customUrl = fake.server.url("/mcp/datetime").toString();
            SkillConfig cfg = new SkillConfig("builtin-datetime", "日期时间查询", "查询日期时间",
                    customUrl, "", "",
                    "[{\"name\":\"poi_search\",\"enabled\":true,\"readOnly\":true,\"parallelSafe\":true}]",
                    true, 1L);
            try (McpToolSession s = McpToolSession.connect(cfg, 5000)) {
                assertTrue(s.tools().containsKey("poi_search"));
                assertTrue(s.tools().get("poi_search").executionTraits().readOnly());
                assertNotNull(fake.lastRequest);
                assertEquals("/mcp/datetime", fake.lastRequest.getPath());
            }
        }
    }

    @Test
    void unreachableServerThrowsIOException() throws Exception {
        // 连接拒绝（127.0.0.1:1 无监听）：SDK 抛 RuntimeException，connect 统一转 IOException
        SkillConfig cfg = new SkillConfig("amap-maps", "高德地图", "导航",
                "http://127.0.0.1:1/mcp", "", "", "", true, 1L);
        assertThrows(IOException.class, () -> McpToolSession.connect(cfg, 1000));
    }

    @Test void grantRevokedDuringReservationCannotReachMcp() throws Exception {
        var allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var delegate = new StageGate() {
            public boolean tryStart() { return true; }
            public AttemptTicket reserve(AttemptTicket.Reservation quote) {
                count.incrementAndGet();
                allowed.set(false);
                return AttemptTicket.FREE;
            }
        };
        var gate = new ReadDispatchGate(delegate, allowed::get);
        try (var fake = new FakeMcpServer();
             var session = McpToolSession.connect(new SkillConfig("a","b","c",fake.url(),"","","",true,1L),5000)) {
            assertThrows(com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure.class,
                    () -> session.callTool("poi_search", "{}", gate));
            assertEquals(1, count.get());
            assertEquals(0, fake.callCount.get());
        }
    }
}
