package com.autovoice.server.skillmcp;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

class SkillPlatformClientTest {

    @Test void onlyOneMatchingHeaderCanAttestFrozenConnections() throws Exception {
        var json = new ObjectMapper();
        var config = new PlatformConfig("rel-1", 1, "a".repeat(64), "", List.of("a".repeat(64)), "", "",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), java.util.Map.of(), java.util.Map.of());
        String body = json.writeValueAsString(config.withFrozenConnections(true));
        assertFalse(body.contains("frozenConnections"), "preserve #259 strict wire schema");
        server.enqueue(new MockResponse().setBody(body).addHeader(PlatformConfig.PINS_HEADER, "v2"));
        assertTrue(client.fetchPlatformConfig().frozenConnections());
        server.enqueue(new MockResponse().setBody(body).addHeader(PlatformConfig.PINS_HEADER, "none")
                .addHeader(PlatformConfig.PINS_HEADER, "v2"));
        assertFalse(client.fetchPlatformConfig().frozenConnections());
        server.enqueue(new MockResponse().setBody("{\"frozenConnections\":true," + body.substring(1)));
        assertFalse(client.fetchPlatformConfig().frozenConnections());
    }

    @Test void unavailableProjectionMustNotSelectLegacyTools() {
        server.enqueue(new MockResponse().setResponseCode(503));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, client::fetchPlatformConfig);
        server.enqueue(new MockResponse().setBody("broken"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, client::fetchPlatformConfig);
    }

    @Test void coldPullRejectsMissingOrIncompleteReleaseIdentity() throws Exception {
        for (var body : List.of("null", "{}", "{\"releaseSeq\":2,\"releaseId\":\"rel-2\"}")) {
            server.enqueue(new MockResponse().setBody(body));
            assertThrows(IllegalStateException.class, client::fetchPlatformConfig);
        }
        server.enqueue(new MockResponse().setResponseCode(204));
        assertThrows(IllegalStateException.class, client::fetchPlatformConfig);
    }

    private final MockWebServer server = new MockWebServer();
    private final SkillPlatformClient client = new SkillPlatformClient(server.url("/").toString(), "tok-123");

    @AfterEach
    void stop() throws IOException {
        server.shutdown();
    }

    @Test
    void fetchEnabledParsesAndSendsToken() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("[{\"id\":\"amap-maps\",\"name\":\"高德地图\",\"description\":\"导航\","
                        + "\"mcpUrl\":\"https://mcp.example.com/mcp\",\"authHeader\":\"x-api-key\","
                        + "\"authValue\":\"secret-key\",\"toolsJson\":\"[{\\\"name\\\":\\\"poi_search\\\",\\\"enabled\\\":true}]\","
                        + "\"enabled\":true,\"updatedAt\":1723500000000}]"));
        SkillPlatformClient client = new SkillPlatformClient(server.url("/").toString(), "tok-123");
        List<SkillConfig> cfgs = client.fetchEnabled();
        assertEquals(1, cfgs.size());
        SkillConfig c = cfgs.get(0);
        assertEquals("amap-maps", c.id());
        assertEquals("secret-key", c.authValue()); // 网关拉取必须拿到明文凭据
        assertEquals("[{\"name\":\"poi_search\",\"enabled\":true}]", c.toolsJson());
        RecordedRequest r = server.takeRequest(3, TimeUnit.SECONDS);
        assertEquals("/api/skills?enabled=true", r.getPath());
        assertEquals("tok-123", r.getHeader("X-Skill-Service-Token"));
    }

    @Test
    void emptyUrlDisablesClient() throws Exception {
        SkillPlatformClient client = new SkillPlatformClient("  ", "t");
        assertFalse(client.isEnabled());
        assertTrue(client.fetchEnabled().isEmpty());
    }

    @Test
    void non2xxThrows() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(500));
        SkillPlatformClient client = new SkillPlatformClient(server.url("/").toString(), "t");
        assertThrows(IOException.class, client::fetchEnabled);
    }

    @Test
    void fetchSystemPromptReturnsValue() throws Exception {
        server.enqueue(new okhttp3.mockwebserver.MockResponse()
                .setResponseCode(200)
                .setBody("{\"value\":\"你是助手\"}"));
        assertEquals("你是助手", client.fetchSystemPrompt());
    }

    @Test
    void fetchSystemPromptNullWhenServerError() throws Exception {
        server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(500));
        assertNull(client.fetchSystemPrompt());
    }

    @Test
    void fetchSystemPromptNullWhenNotEnabled() {
        SkillPlatformClient off = new SkillPlatformClient("", "t");
        assertNull(off.fetchSystemPrompt());
    }

    @Test
    void fetchSystemPromptNullWhenMalformedBody() throws Exception {
        server.enqueue(new okhttp3.mockwebserver.MockResponse()
                .setResponseCode(200)
                .setBody("not-json"));
        assertNull(client.fetchSystemPrompt());
    }
}
