package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.invite.UploadAccess;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TelemetryAuthInterceptorTest {

    private static MockHttpServletRequest request(String method) {
        var request = new MockHttpServletRequest();
        request.setMethod(method);
        return request;
    }

    @Test
    void invitationRejectsAnonymousTtsEventsBeforeIngest() throws Exception {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("access", (UploadAccess) (method, path, auth, proof) -> {
            throw new AssertionError("Anonymous request must be rejected before authorization");
        });
        var interceptor = new TelemetryAuthInterceptor("", "", "", true, beans.getBeanProvider(UploadAccess.class));
        var request = request("POST");
        request.setRequestURI("/api/telemetry/events");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, request.getRequestURI());
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        assertEquals("{\"error\":\"invalid_proof\"}", response.getContentAsString());
    }

    @Test
    void blankConfigurationKeepsDemoCompatibility() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("");
        assertTrue(interceptor.preHandle(request("POST"), new MockHttpServletResponse(), new Object()));
        assertTrue(interceptor.preHandle(request("GET"), new MockHttpServletResponse(), new Object()));
    }

    @Test
    void configuredTokenRejectsMissingOrWrongHeaderAndAcceptsMatch() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("secret");
        var missingResponse = new MockHttpServletResponse();
        interceptor.preHandle(request("POST"), missingResponse, new Object());
        assertEquals(401, missingResponse.getStatus());

        var wrong = request("POST");
        wrong.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "wrong");
        var wrongResponse = new MockHttpServletResponse();
        interceptor.preHandle(wrong, wrongResponse, new Object());
        assertEquals(401, wrongResponse.getStatus());

        var valid = request("POST");
        valid.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "secret");
        assertTrue(interceptor.preHandle(valid, new MockHttpServletResponse(), new Object()));
    }

    // ---------- D03a:上传(设备)与查询(管理员)分权 ----------

    @Test
    void uploadRequiresAccessTokenAndRejectsAdminToken() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "admin-secret");

        var withAccess = request("POST");
        withAccess.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "access-secret");
        assertTrue(interceptor.preHandle(withAccess, new MockHttpServletResponse(), new Object()));

        var withAdmin = request("POST");
        withAdmin.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "admin-secret");
        var response = new MockHttpServletResponse();
        interceptor.preHandle(withAdmin, response, new Object());
        assertEquals(401, response.getStatus(), "管理令牌不能用于设备上传");
    }

    @Test
    void queryRequiresAdminTokenAndRejectsDeviceUploadToken() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "admin-secret");

        var withAdmin = request("GET");
        withAdmin.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "admin-secret");
        assertTrue(interceptor.preHandle(withAdmin, new MockHttpServletResponse(), new Object()));

        var withAccess = request("GET");
        withAccess.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "access-secret");
        var response = new MockHttpServletResponse();
        interceptor.preHandle(withAccess, response, new Object());
        assertEquals(401, response.getStatus(), "上传凭据不能查询遥测记录");
    }

    @Test
    void blankAdminTokenFallsBackToAccessTokenForQueries() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "");
        var query = request("GET");
        query.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "access-secret");
        assertTrue(interceptor.preHandle(query, new MockHttpServletResponse(), new Object()),
                "本地/demo 兼容:未配置管理令牌时查询沿用接入令牌");
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        return request;
    }

    @Test
    void diagnosticWindowRequiresAdminAndRejectsIngestAndViewerTokens() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "admin-secret", "viewer-secret");
        for (String token : new String[]{"access-secret", "viewer-secret"}) {
            var denied = request("POST", "/api/telemetry/audio/diagnostic");
            denied.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, token);
            var response = new MockHttpServletResponse();
            interceptor.preHandle(denied, response, new Object());
            assertEquals(401, response.getStatus(), token + " 不得开启诊断录音");
        }
        var allowed = request("POST", "/api/telemetry/audio/diagnostic");
        allowed.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "admin-secret");
        assertTrue(interceptor.preHandle(allowed, new MockHttpServletResponse(), new Object()));
        assertEquals("admin", allowed.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE));
    }

    @Test
    void v2PathsHaveExplicitRoleRules() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "admin-secret", "viewer-secret");
        var ingest = request("POST", "/api/v2/telemetry/ingest");
        ingest.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "access-secret");
        assertTrue(interceptor.preHandle(ingest, new MockHttpServletResponse(), new Object()));
        assertEquals("ingest", ingest.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE));

        var viewer = request("GET", "/api/v2/telemetry/overview");
        viewer.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "viewer-secret");
        assertTrue(interceptor.preHandle(viewer, new MockHttpServletResponse(), new Object()));
        assertEquals("viewer", viewer.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE));

        var admin = request("GET", "/api/v2/telemetry/turns/t1");
        admin.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "admin-secret");
        assertTrue(interceptor.preHandle(admin, new MockHttpServletResponse(), new Object()));
        assertEquals("admin", admin.getAttribute(TelemetryAuthInterceptor.ROLE_ATTRIBUTE));

        var uploadWithViewer = request("POST", "/api/v2/telemetry/ingest");
        uploadWithViewer.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "viewer-secret");
        var response = new MockHttpServletResponse();
        interceptor.preHandle(uploadWithViewer, response, new Object());
        assertEquals(401, response.getStatus());

        var audio = request("GET", "/api/telemetry/audio/a.wav");
        audio.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "viewer-secret");
        var audioResponse = new MockHttpServletResponse();
        interceptor.preHandle(audio, audioResponse, new Object());
        assertEquals(401, audioResponse.getStatus());
    }

    @Test
    void viewerTokenIsNeverAcceptedForUploadsOrAdminResources() throws Exception {
        var interceptor = new TelemetryAuthInterceptor("access-secret", "admin-secret", "viewer-secret");
        for (String path : new String[]{"/api/telemetry/round", "/api/telemetry/events",
                "/api/telemetry/audio"}) {
            var upload = request("POST", path);
            upload.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "viewer-secret");
            var response = new MockHttpServletResponse();
            interceptor.preHandle(upload, response, new Object());
            assertEquals(401, response.getStatus(), path);
        }
        var viewerRead = request("GET", "/api/telemetry/rounds");
        viewerRead.addHeader(TelemetryAuthInterceptor.TOKEN_HEADER, "viewer-secret");
        assertTrue(interceptor.preHandle(viewerRead, new MockHttpServletResponse(), new Object()),
                "只读令牌应可访问查询端点");
    }
}
