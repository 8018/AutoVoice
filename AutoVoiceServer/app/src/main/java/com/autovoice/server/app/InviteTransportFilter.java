package com.autovoice.server.app;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.Collections;

/** Use the container's mapped path and physical peer. Forwarded header rewriting must be off. */
final class InviteTransportFilter extends OncePerRequestFilter {
    private final boolean trustLocalProxy;

    InviteTransportFilter(boolean trustLocalProxy) {
        this.trustLocalProxy = trustLocalProxy;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws IOException, ServletException {
        String path = request.getServletPath();
        String peer = request.getRemoteAddr();
        boolean local = "127.0.0.1".equals(peer) || "::1".equals(peer) || "0:0:0:0:0:0:0:1".equals(peer);
        boolean internal = path.startsWith("/internal/invite");
        boolean protectedPath = path.startsWith("/api/invite") || path.startsWith("/ws")
                || path.startsWith("/api/telemetry") || path.startsWith("/api/v2/telemetry")
                || path.startsWith("/telemetry");
        boolean proxied = local && trustLocalProxy && Collections.list(request.getHeaders("X-Forwarded-Proto"))
                .equals(java.util.List.of("https"));
        if (internal && (!local || request.getHeader("Forwarded") != null
                || request.getHeader("X-Forwarded-For") != null || request.getHeader("X-Forwarded-Proto") != null)
                || protectedPath && !request.isSecure() && !proxied) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        if (internal || protectedPath) response.setHeader("Cache-Control", "no-store");
        chain.doFilter(request, response);
    }
}
