package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.*;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "autovoice.skill-manager.db-path=${java.io.tmpdir}/web-search-${random.uuid}.db",
        "autovoice.skill-manager.admin-token=test-admin", "autovoice.skill-manager.service-token=test-token",
        "autovoice.skill-manager.gateway-webhook-url=", "DEEPSEEK_API_KEY=test-key"
})
class WebSearchMcpControllerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final MockWebServer upstream = new MockWebServer();
    private WebSearchMcpController controller;
    @Autowired SqliteSkillStore store;
    @Autowired SkillService service;

    @BeforeEach void setup() throws Exception {
        upstream.start();
        controller = new WebSearchMcpController("key", "token", upstream.url("/v1/tools/search").toString(),
                Clock.fixed(Instant.parse("2026-12-13T01:00:00Z"), ZoneOffset.UTC));
    }
    @AfterEach void close() throws Exception { upstream.shutdown(); }

    @Test void discoveryAndToggle() throws Exception {
        var skill = store.findById("builtin-web-search");
        assertTrue(skill.enabled());
        assertEquals("env:SKILL_SERVICE_TOKEN", skill.authValue());
        assertTrue(JSON.readTree(skill.toolsJson()).get(0).path("readOnly").asBoolean());
        assertEquals("web_search", new McpDiscoveryClient(5000)
                .discover(skill.mcpUrl(), skill.authHeader(), skill.authValue()).getFirst().name());
        assertFalse(service.setEnabled(skill.id(), false).enabled());
        assertTrue(service.setEnabled(skill.id(), true).enabled());
    }

    private JsonNode call(Map<String, ?> args) throws Exception {
        var req = new MockHttpServletRequest();
        req.addHeader("X-Skill-Token", "token");
        String rpc = JSON.writeValueAsString(Map.of("id",1, "method","tools/call",
                "params", Map.of("name","web_search","arguments",args)));
        return JSON.readTree(controller.handlePost(rpc, req).getBody()).path("result");
    }

    @Test void rejectUnauthorizedMissingCityAndCoordinates() throws Exception {
        assertEquals(401, controller.handlePost("{\"method\":\"tools/call\"}",
                new MockHttpServletRequest()).getStatusCode().value());
        assertTrue(call(Map.of("mode","local")).path("isError").asBoolean());
        assertTrue(call(Map.of("mode","city","city","上海","query","31.12345,121.12345")).path("isError").asBoolean());
        assertEquals(0, upstream.getRequestCount());
    }

    @Test void filterDatesDuplicatesAndUnsafeUrls() throws Exception {
        upstream.enqueue(new MockResponse().setBody("""
                {"results":[
                  {"title":"北京要闻","url":"https://example.org/a","date":"2026-12-12T16:00:00+00:00","snippet":"新消息"},
                  {"title":"北京要闻！","url":"https://example.org/b","date":"2026-12-13T00:00:00Z"},
                  {"title":"昨日","url":"https://example.org/c","date":"2026-12-12T15:00:00Z"},
                  {"title":"未知","url":"https://example.org/d"},
                  {"title":"未来","url":"https://example.org/e","date":"2026-12-14T00:00:00Z"},
                  {"title":"非法","url":"javascript:bad","date":"2026-12-13T00:00:00Z"}]}
                """));
        var result = call(Map.of("mode","city","city","北京","today",true));
        var rows = JSON.readTree(result.at("/content/0/text").asText()).path("results");
        assertEquals(1, rows.size());
        assertEquals("example.org", rows.get(0).path("source").asText());
        var request = upstream.takeRequest();
        assertEquals("Bearer key", request.getHeader("Authorization"));
        assertTrue(request.getBody().readUtf8().contains("2026-12-13 北京 本地新闻"));
    }

    @Test void internationalAndGeneralAndFailure() throws Exception {
        upstream.enqueue(new MockResponse().setBody("{\"results\":[]}"));
        assertTrue(call(Map.of("mode","international")).toString().contains("未找到"));
        assertTrue(upstream.takeRequest().getBody().readUtf8().contains("国际新闻"));
        upstream.enqueue(new MockResponse().setBody("{\"results\":[{\"title\":\"百科\",\"url\":\"https://example.org\"}]}"));
        assertTrue(call(Map.of("mode","web","query","地理")).toString().contains("百科"));
        upstream.enqueue(new MockResponse().setResponseCode(429).setBody("secret-error"));
        var error = call(Map.of("mode","local","city","上海"));
        assertTrue(error.path("isError").asBoolean());
        assertFalse(error.toString().contains("secret-error"));
    }
}
