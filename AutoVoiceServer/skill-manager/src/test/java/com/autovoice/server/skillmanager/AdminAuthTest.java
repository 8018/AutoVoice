package com.autovoice.server.skillmanager;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "autovoice.skill-manager.db-path=${java.io.tmpdir}/skill-mgr-auth-${random.uuid}.db",
        "autovoice.skill-manager.admin-token=admin-secret",
        "autovoice.skill-manager.service-token=svc-secret"})
@AutoConfigureMockMvc
class AdminAuthTest {

    @Autowired MockMvc mvc;

    @Test
    void studioRequiresAdminSessionAndKeepsGatewayConfigurationSeparate() throws Exception {
        mvc.perform(get("/api/admin/studio").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isUnauthorized());
        Cookie cookie = login();
        mvc.perform(post("/api/admin/studio/drafts").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {"id":"first","revision":0,"name":"规则","instructions":"仅翻译","bindings":[],"examples":[]}
                            """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        mvc.perform(get("/api/admin/studio").cookie(cookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.snapshot").isNotEmpty())
                .andExpect(jsonPath("$.state.drafts[0].instructions").value("仅翻译"));
        mvc.perform(get("/api/skills/first").cookie(cookie)).andExpect(status().isNotFound());
    }

    @Test
    void wrongPasswordRejected() throws Exception {
        mvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void emptyPasswordRejected() throws Exception {
        mvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongServiceTokenRejected() throws Exception {
        mvc.perform(get("/api/skills").param("enabled", "true")
                        .header("X-Skill-Service-Token", "wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void emptyServiceTokenHeaderRejected() throws Exception {
        mvc.perform(get("/api/skills").param("enabled", "true")
                        .header("X-Skill-Service-Token", ""))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutClearsCookie() throws Exception {
        mvc.perform(post("/api/admin/logout"))
                .andExpect(status().isOk())
                .andExpect(cookie().maxAge("skill_admin", 0));
    }

    // ---------- D03b:服务端会话 ----------

    private Cookie login() throws Exception {
        MvcResult result = mvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"admin-secret\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = result.getResponse().getCookie("skill_admin");
        org.junit.jupiter.api.Assertions.assertNotNull(cookie, "登录应签发会话 cookie");
        return cookie;
    }

    @Test
    void loginIssuesHardenedSessionCookieAndAuthorizes() throws Exception {
        Cookie cookie = login();
        org.junit.jupiter.api.Assertions.assertTrue(cookie.isHttpOnly(), "cookie 必须 HttpOnly");
        org.junit.jupiter.api.Assertions.assertEquals("Strict", cookie.getAttribute("SameSite"),
                "跨站不携带,阻断 CSRF 类跨站写入");
        mvc.perform(get("/api/skills").param("enabled", "true").cookie(cookie))
                .andExpect(status().isOk());
    }

    @Test
    void revokedCookieCannotBeReplayed() throws Exception {
        Cookie cookie = login();
        mvc.perform(post("/api/admin/logout").cookie(cookie))
                .andExpect(status().isOk());
        mvc.perform(get("/api/skills").param("enabled", "true").cookie(cookie))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginIsRateLimitedPerSourceIp() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/api/admin/login")
                            .header("X-Forwarded-For", "10.88.88.1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"password\":\"nope\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/admin/login")
                        .header("X-Forwarded-For", "10.88.88.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"admin-secret\"}"))
                .andExpect(status().isTooManyRequests());
        // 其他来源不受影响
        mvc.perform(post("/api/admin/login")
                        .header("X-Forwarded-For", "10.77.77.2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void platformAdminEndpointsRejectServiceTokenAndAcceptAdminSession() throws Exception {
        mvc.perform(get("/api/admin/platform/workspace").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/platform/skills").header("X-Skill-Service-Token", "svc-secret")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/platform/candidates/abc/confirm").header("X-Skill-Service-Token", "svc-secret")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/skills/runtime/revocations")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/skills/runtime/revocations").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isMap());
        mvc.perform(get("/api/skills/platform-config"))
                .andExpect(status().isUnauthorized());
        Cookie cookie = login();
        mvc.perform(get("/api/admin/platform/workspace").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceMode").value("single-admin"))
                .andExpect(jsonPath("$.supportedRanges[0]").value("weather"));
        mvc.perform(get("/api/skills/platform-config").header("X-Skill-Service-Token", "svc-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.releaseId").value("initial"))
                .andExpect(jsonPath("$.releaseSeq").value(0));
    }

    @Test
    void legacyWriteEndpointsAreClosedByDefaultAndKeepLiveSettings() throws Exception {
        Cookie cookie = login();
        mvc.perform(post("/api/skills").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"legacy-write\",\"name\":\"x\",\"mcpUrl\":\"https://x\",\"enabled\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(put("/api/skills/amap-maps").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/skills/amap-maps/enabled").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/skills/amap-maps").cookie(cookie))
                .andExpect(status().isConflict());
        mvc.perform(put("/api/config/system-prompt").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":\"direct-write\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(put("/api/config/chat-system-prompt").cookie(cookie).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":\"direct-chat\"}"))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/config/system-prompt").cookie(cookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value(""));
    }
}
