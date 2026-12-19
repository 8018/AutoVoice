package com.autovoice.server.telemetry;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/** Additional dev network boundary. Existing token checks still run for allowed callers. */
final class QualityClientGuard implements HandlerInterceptor {
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method && "POST".equals(request.getMethod())) {
            if (TelemetryController.class.isAssignableFrom(method.getBeanType())
                    && switch (method.getMethod().getName()) {
                        case "recordRound", "recordEvents", "uploadAudio" -> true;
                        default -> false;
                    }) return true;
            if ("TelemetryV2IngestController".equals(method.getBeanType().getSimpleName())
                    && "ingest".equals(method.getMethod().getName())) return true;
        }
        response.setHeader("Cache-Control", "no-store");
        // Only the local management transport is trusted. Forwarded headers must be disabled.
        String peer = request.getRemoteAddr();
        if ("127.0.0.1".equals(peer) || "::1".equals(peer) || "0:0:0:0:0:0:0:1".equals(peer)) return true;
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        return false;
    }
}
