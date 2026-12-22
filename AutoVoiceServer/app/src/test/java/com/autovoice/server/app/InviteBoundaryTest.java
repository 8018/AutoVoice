package com.autovoice.server.app;

import com.autovoice.server.app.AppConfig.AutovoiceProperties.Gateway;
import com.autovoice.server.telemetry.TelemetryProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.boot.DefaultApplicationArguments;
import static org.junit.jupiter.api.Assertions.*;

class InviteBoundaryTest {
    @Test void rejectsPlaintextAndForgedForwarding() throws Exception {
        for (String path : new String[]{"/ws", "/api/invite/v1/token", "/api/v2/telemetry/ingest", "/api/telemetry/audio"}) {
            assertEquals(403, status(path, false, "127.0.0.1", "https", false));
            assertEquals(403, status(path, false, "192.0.2.2", "https", true));
            assertEquals(403, status(path, false, "::1", "https,http", true));
            assertEquals(200, status(path, false, "::1", "https", true));
            assertEquals(200, status(path, true, "192.0.2.2", "", false));
        }
        assertEquals(200, status("/health/ready", false, "127.0.0.1", "", false));
        assertEquals(403, status("/internal/invite/v1/members", true, "192.0.2.2", "", false));
    }

    private int status(String path, boolean secure, String peer, String forwarded, boolean trust) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        request.setRemoteAddr(peer);
        request.setSecure(secure);
        if (!forwarded.isEmpty()) request.addHeader("X-Forwarded-Proto", forwarded);
        var response = new MockHttpServletResponse();
        new InviteTransportFilter(trust).doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test void inviteModeReplacesOnlyStaticDeviceAndUploadTokens() {
        var gateway = new Gateway(true, "{}", 32);
        var args = new DefaultApplicationArguments();
        var telemetry = new TelemetryProperties(true, "db", "audio", 7, "", "admin");
        assertDoesNotThrow(() -> new ProductionConfigGuard(gateway, telemetry, true).run(args));
        assertThrows(IllegalStateException.class, () ->
                new ProductionConfigGuard(new Gateway(false, "{}", 32), telemetry, true).run(args));
        assertThrows(IllegalStateException.class, () ->
                new ProductionConfigGuard(gateway, new TelemetryProperties(true, "db", "audio", 7, "", ""), true).run(args));
    }
}
