package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "autovoice.skill-manager.db-path=${java.io.tmpdir}/skill-mgr-datetime-${random.uuid}.db",
                "autovoice.skill-manager.admin-token=admin-secret",
                "autovoice.skill-manager.service-token=svc-secret",
                "autovoice.skill-manager.gateway-webhook-url=",
                "autovoice.skill-manager.seed-builtin-datetime=true"
        })
class DatetimeMcpControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired SqliteSkillStore store;
    @Autowired SkillService service;
    @Autowired BuiltinDatetimeSkillSeeder seeder;

    @Test
    void mcpDiscoveryClientWorksAgainstRealDatetimeEndpoint() throws Exception {
        McpDiscoveryClient discovery = new McpDiscoveryClient(5_000);
        String url = "http://127.0.0.1:" + port + DatetimeMcpController.PATH;
        List<ToolInfo> tools = discovery.discover(url, "", "");
        assertEquals(1, tools.size());
        assertEquals(DatetimeMcpController.TOOL_NAME, tools.get(0).name());
        assertTrue(tools.get(0).description().contains("日期"));
    }

    @Test
    void seederRegistersAndEnablesOnceWithoutOverwritingAdminDelete() throws Exception {
        SkillRecord seeded = store.findById(BuiltinDatetimeSkillSeeder.SKILL_ID);
        assertNotNull(seeded);
        assertTrue(seeded.enabled());
        assertEquals("llm", seeded.scope());
        assertTrue(seeded.mcpUrl().endsWith(DatetimeMcpController.PATH));

        JsonNode tools = MAPPER.readTree(seeded.toolsJson());
        assertEquals(1, tools.size());
        assertEquals(DatetimeMcpController.TOOL_NAME, tools.get(0).path("name").asText());
        assertTrue(tools.get(0).path("readOnly").asBoolean());
        assertTrue(tools.get(0).path("parallelSafe").asBoolean());
        assertFalse(tools.get(0).path("cacheSuccess").asBoolean());

        // 管理员删除后，再次触发 seeder 不会重新创建
        service.delete(BuiltinDatetimeSkillSeeder.SKILL_ID);
        assertNull(store.findById(BuiltinDatetimeSkillSeeder.SKILL_ID));
        seeder.seedIfNeeded();
        assertNull(store.findById(BuiltinDatetimeSkillSeeder.SKILL_ID));
    }

    @Test
    void deterministicDatetimeQueryAcrossTimezonesAndOffsets() throws Exception {
        // 2026-12-11T11:36:23Z = 2026-12-11 19:36:23 Asia/Shanghai (Friday)
        Clock fixed = Clock.fixed(Instant.parse("2026-12-11T11:36:23Z"), ZoneOffset.UTC);
        DatetimeMcpController controller = new DatetimeMcpController(fixed);

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, controller.getSse().getStatusCode());
        assertEquals(HttpStatus.OK, controller.deleteSession().getStatusCode());

        // initialize
        MockHttpServletRequest initReq = new MockHttpServletRequest("POST", DatetimeMcpController.PATH);
        initReq.addHeader("MCP-Protocol-Version", "2025-11-25");
        ResponseEntity<String> initResp = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", initReq);
        assertEquals(HttpStatus.OK, initResp.getStatusCode());
        assertEquals("datetime-session", initResp.getHeaders().getFirst("MCP-Session-Id"));
        JsonNode initBody = MAPPER.readTree(initResp.getBody());
        assertEquals("autovoice-datetime-mcp", initBody.path("result").path("serverInfo").path("name").asText());

        // notifications/initialized
        ResponseEntity<String> notifResp = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                new MockHttpServletRequest());
        assertEquals(HttpStatus.ACCEPTED, notifResp.getStatusCode());

        // ping
        ResponseEntity<String> pingResp = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
                new MockHttpServletRequest());
        assertEquals(HttpStatus.OK, pingResp.getStatusCode());

        // default Asia/Shanghai
        JsonNode shanghai = callTool(controller, "{}");
        assertEquals("2026-12-11", shanghai.path("date").asText());
        assertEquals("19:36:23", shanghai.path("time").asText());
        assertEquals("星期五", shanghai.path("weekday").asText());
        assertEquals("晚上", shanghai.path("period").asText());
        assertEquals("Asia/Shanghai", shanghai.path("timezone").asText());
        assertEquals("+08:00", shanghai.path("utcOffset").asText());
        assertEquals(0, shanghai.path("offsetDays").asInt());

        // city alias: 东京 (+09:00)
        JsonNode tokyo = callTool(controller, "{\"timezone\":\"东京\"}");
        assertEquals("2026-12-11", tokyo.path("date").asText());
        assertEquals("20:36:23", tokyo.path("time").asText());
        assertEquals("Asia/Tokyo", tokyo.path("timezone").asText());

        // IANA timezone + offsetDays: America/New_York (-05:00) + 1 day
        JsonNode nyTomorrow = callTool(controller, "{\"timezone\":\"America/New_York\",\"offsetDays\":1}");
        assertEquals("2026-12-12", nyTomorrow.path("date").asText());
        assertEquals("06:36:23", nyTomorrow.path("time").asText());
        assertEquals("星期六", nyTomorrow.path("weekday").asText());
        assertEquals("早上", nyTomorrow.path("period").asText());
        assertEquals(1, nyTomorrow.path("offsetDays").asInt());
        assertTrue(nyTomorrow.path("summary").asText().contains("+1"));

        // invalid timezone -> tool error (isError=true)
        ResponseEntity<String> badTz = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + DatetimeMcpController.TOOL_NAME + "\",\"arguments\":{\"timezone\":\"Mars/Olympus\"}}}",
                new MockHttpServletRequest());
        assertTrue(MAPPER.readTree(badTz.getBody()).path("result").path("isError").asBoolean());

        // out-of-range offsetDays -> tool error (isError=true)
        ResponseEntity<String> badOffset = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + DatetimeMcpController.TOOL_NAME + "\",\"arguments\":{\"offsetDays\":99999}}}",
                new MockHttpServletRequest());
        assertTrue(MAPPER.readTree(badOffset.getBody()).path("result").path("isError").asBoolean());

        // unknown tool -> JSON-RPC -32602
        ResponseEntity<String> unknownTool = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"unknown\",\"arguments\":{}}}",
                new MockHttpServletRequest());
        assertEquals(-32602, MAPPER.readTree(unknownTool.getBody()).path("error").path("code").asInt());

        // unknown method -> JSON-RPC -32601
        ResponseEntity<String> unknownMethod = controller.handlePost(
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/list\"}",
                new MockHttpServletRequest());
        assertEquals(-32601, MAPPER.readTree(unknownMethod.getBody()).path("error").path("code").asInt());
    }

    private static JsonNode callTool(DatetimeMcpController controller, String argumentsJson) throws Exception {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\""
                + DatetimeMcpController.TOOL_NAME + "\",\"arguments\":" + argumentsJson + "}}";
        ResponseEntity<String> resp = controller.handlePost(req, new MockHttpServletRequest());
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        JsonNode root = MAPPER.readTree(resp.getBody());
        assertFalse(root.path("result").path("isError").asBoolean());
        String text = root.path("result").path("content").get(0).path("text").asText();
        return MAPPER.readTree(text);
    }
}
