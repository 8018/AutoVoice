package com.autovoice.server.telemetry;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Telemetry 2.0 path + role authentication.
 *
 * <ul>
 *   <li>{@code INGEST} (access token): v1/v2 upload endpoints;</li>
 *   <li>{@code VIEWER} (viewer token, falling back to admin): read endpoints, transcripts redacted;</li>
 *   <li>{@code ADMIN} (admin token, falling back to access for local demo): viewer reads plus
 *       diagnostic audio window / WAV download.</li>
 * </ul>
 *
 * <p>An empty token configuration keeps local/demo compatibility. Production fail-closed
 * configuration is enforced separately by {@code ProductionConfigGuard}.</p>
 */
final class TelemetryAuthInterceptor implements HandlerInterceptor {

    static final String TOKEN_HEADER = "X-Telemetry-Token";
    /** Request attribute consumed by v2 query controllers to decide raw transcript access. */
    static final String ROLE_ATTRIBUTE = "autovoice.telemetry.role";
    static final String ROLE_INGEST = "ingest";
    static final String ROLE_VIEWER = "viewer";
    static final String ROLE_ADMIN = "admin";

    private final String accessToken;
    private final String adminToken;
    private final String viewerToken;

    /** Legacy single-token constructor. */
    TelemetryAuthInterceptor(String accessToken) {
        this(accessToken, "", "");
    }

    /** Legacy two-token constructor (viewer falls back to admin). */
    TelemetryAuthInterceptor(String accessToken, String adminToken) {
        this(accessToken, adminToken, "");
    }

    TelemetryAuthInterceptor(String accessToken, String adminToken, String viewerToken) {
        this.accessToken = normalize(accessToken);
        this.adminToken = normalize(adminToken);
        this.viewerToken = normalize(viewerToken);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        EndpointRule rule = ruleFor(request.getMethod(), pathOf(request));
        String role = authorize(rule, request.getHeader(TOKEN_HEADER));
        if (role != null) {
            request.setAttribute(ROLE_ATTRIBUTE, role);
            return true;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json; charset=utf-8");
        response.getWriter().write("{\"error\":\"unauthorized\"}");
        return false;
    }

    private String authorize(EndpointRule rule, String given) {
        boolean allBlank = accessToken.isBlank() && adminToken.isBlank() && viewerToken.isBlank();
        if (allBlank) {
            // Demo compatibility: keep the strongest role so local read views still work.
            return rule == EndpointRule.INGEST ? ROLE_INGEST : ROLE_ADMIN;
        }
        if (given == null || given.isBlank()) {
            return null;
        }
        String effectiveAdmin = adminToken.isBlank() ? accessToken : adminToken;
        String effectiveViewer = viewerToken.isBlank() ? effectiveAdmin : viewerToken;
        if (rule == EndpointRule.INGEST) {
            return matches(given, accessToken) ? ROLE_INGEST : null;
        }
        if (rule == EndpointRule.ADMIN) {
            return matches(given, effectiveAdmin) ? ROLE_ADMIN : null;
        }
        // VIEWER endpoints also accept the stronger ADMIN credential.
        if (matches(given, effectiveAdmin)) {
            return ROLE_ADMIN;
        }
        if (!effectiveViewer.isBlank() && matches(given, effectiveViewer)) {
            return ROLE_VIEWER;
        }
        return null;
    }

    private static boolean matches(String given, String expected) {
        return expected != null && !expected.isBlank() && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    private enum EndpointRule { INGEST, VIEWER, ADMIN }

    private static EndpointRule ruleFor(String method, String path) {
        String upper = method == null ? "" : method.toUpperCase();
        if (path.equals("/api/v2/telemetry/ingest") && upper.equals("POST")) {
            return EndpointRule.INGEST;
        }
        if (path.equals("/api/v2/telemetry/audio") && upper.equals("POST")) {
            return EndpointRule.INGEST;
        }
        if (path.equals("/api/telemetry/audio/diagnostic")) {
            return EndpointRule.ADMIN;
        }
        if (path.startsWith("/api/telemetry/audio/") && upper.equals("GET")) {
            return EndpointRule.ADMIN;
        }
        if (path.startsWith("/api/v2/telemetry/")) {
            return upper.equals("GET") ? EndpointRule.VIEWER : EndpointRule.ADMIN;
        }
        // Legacy quality views can expose raw transcripts when capture is enabled; keep
        // them admin-only instead of widening them to the new read-only viewer role.
        if (path.startsWith("/api/telemetry/quality")) {
            return EndpointRule.ADMIN;
        }
        if (path.startsWith("/api/telemetry/")) {
            if (upper.equals("GET")) {
                return EndpointRule.VIEWER;
            }
            if (upper.equals("POST")) {
                return EndpointRule.INGEST;
            }
        }
        // Backward-compatible default for legacy tests/callers with no servlet path.
        return upper.equals("POST") ? EndpointRule.INGEST : EndpointRule.VIEWER;
    }

    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return uri.length() > 1 && uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    private static String normalize(String value) {
        return value == null ? "" : value;
    }
}
