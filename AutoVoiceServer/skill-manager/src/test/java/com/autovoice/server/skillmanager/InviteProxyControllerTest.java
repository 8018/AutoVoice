package com.autovoice.server.skillmanager;

import jakarta.servlet.http.Cookie;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetAddress;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InviteProxyControllerTest {
    @Test void requiresBrowserSessionAndSameOrigin() throws Exception {
        try (var server = new MockWebServer()) {
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            var token = UUID.randomUUID().toString();
            var sessions = new AdminSessionStore(System::currentTimeMillis, 60000);
            var cookie = new Cookie(AdminController.COOKIE_NAME, sessions.create());
            var origin = "http://127.0.0.1:" + server.getPort();
            var mvc = MockMvcBuilders.standaloneSetup(new InviteProxyController(sessions, origin, token, "https://admin.example.org"))
                    .addInterceptors(new AdminAuthInterceptor(sessions, "generic")).build();
            var path = "/api/admin/invite/members";
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("X-Skill-Service-Token", "generic")).andExpect(status().isForbidden());
            mvc.perform(post(path).cookie(cookie).header("Origin", "https://admin.example.org"))
                    .andExpect(status().isForbidden());
            mvc.perform(post(path).cookie(cookie).header("Origin", "https://example.org").header("X-Invite-CSRF", "1"))
                    .andExpect(status().isForbidden());
            assertEquals(0, server.getRequestCount());
            server.enqueue(new MockResponse().setBody("{\"code\":\"sample\"}"));
            mvc.perform(post(path).cookie(cookie).header("Origin", "https://admin.example.org").header("X-Invite-CSRF", "1")
                    .contentType("application/json").content("{}")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value("sample"))
                    .andExpect(header().doesNotExist("X-Invite-Service-Token"));
            var request = server.takeRequest();
            assertEquals("/internal/invite/v1/members", request.getPath());
            assertEquals(token, request.getHeader("X-Invite-Service-Token"));
            assertNull(request.getHeader("Cookie"));
            server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", origin + "/other"));
            mvc.perform(get(path).cookie(cookie)).andExpect(status().isServiceUnavailable());
            sessions.revoke(cookie.getValue());
            mvc.perform(get(path).cookie(cookie)).andExpect(status().isUnauthorized());
            assertEquals(2, server.getRequestCount());
        }
    }
}
