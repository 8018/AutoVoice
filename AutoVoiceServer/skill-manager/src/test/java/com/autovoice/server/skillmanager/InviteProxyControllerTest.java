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
    @Test void costsRequireSessionAndProtectedWrites() throws Exception {
        try (var server = new MockWebServer()) {
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            var sessions = new AdminSessionStore(System::currentTimeMillis, 60000);
            var cookie = new Cookie(AdminController.COOKIE_NAME, sessions.create());
            var origin = "https://admin.example.org";
            var token = UUID.randomUUID().toString();
            var mvc = MockMvcBuilders.standaloneSetup(new InviteProxyController(sessions,
                            "http://127.0.0.1:" + server.getPort(), token, origin))
                    .addInterceptors(new AdminAuthInterceptor(sessions, "generic")).build();
            var path = "/api/admin/invite/costs";
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("X-Skill-Service-Token", "generic")).andExpect(status().isForbidden());
            mvc.perform(get(path).cookie(cookie).header("Origin", "null")).andExpect(status().isForbidden());
            for (String suffix : new String[]{"/invoice", "/reset"}) {
                mvc.perform(post(path + suffix).cookie(cookie).header("Origin", origin)).andExpect(status().isForbidden());
                mvc.perform(post(path + suffix).cookie(cookie).header("Origin", "https://example.org")
                        .header("X-Invite-CSRF", "1")).andExpect(status().isForbidden());
            }
            assertEquals(0, server.getRequestCount());
            server.enqueue(new MockResponse().setBody("""
                    {"cycle":2,"level":90,"invoices":[{"date":"2026-12-20","service":"CHAT_ASR","nanos":12,"estimatedNanos":5}]}
                    """));
            mvc.perform(get(path).cookie(cookie)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.invoices[0].estimatedNanos").value(5))
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().doesNotExist("X-Invite-Service-Token"));
            assertEquals("/internal/invite/v1/costs", server.takeRequest().getPath());
            server.enqueue(new MockResponse().setBody("{\"ok\":true}"));
            mvc.perform(post(path + "/invoice").cookie(cookie).header("Origin", origin).header("X-Invite-CSRF", "1")
                    .contentType("application/json").content("{\"date\":\"2026-12-20\",\"service\":\"CHAT_ASR\",\"nanos\":6000000001}"))
                    .andExpect(status().isOk());
            var write = server.takeRequest();
            assertEquals("/internal/invite/v1/costs/invoice", write.getPath());
            assertEquals(token, write.getHeader("X-Invite-Service-Token"));
            assertNull(write.getHeader("Cookie"));
            assertTrue(write.getBody().readUtf8().contains("6000000001"));
            server.enqueue(new MockResponse().setResponseCode(409).setBody("private"));
            mvc.perform(post(path + "/reset").cookie(cookie).header("Origin", origin).header("X-Invite-CSRF", "1")
                    .contentType("application/json").content("{\"expectedCycle\":2,\"confirmed\":true}"))
                    .andExpect(status().isConflict()).andExpect(content().json("{\"error\":\"invite_failed\"}"));
            assertEquals("/internal/invite/v1/costs/reset", server.takeRequest().getPath());
        }
    }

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
