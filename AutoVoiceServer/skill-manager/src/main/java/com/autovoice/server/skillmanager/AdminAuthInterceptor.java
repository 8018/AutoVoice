package com.autovoice.server.skillmanager;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 认证身份由服务端判定。运行时投影只接受服务令牌，管理会话读取脱敏视图。
 */
public class AdminAuthInterceptor implements HandlerInterceptor {

    public static final String SERVICE_TOKEN_HEADER = "X-Skill-Service-Token";

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.METHOD)
    @interface GatewayList {}

    static final String GATEWAY = AdminAuthInterceptor.class.getName() + ".gateway";
    private final AdminSessionStore sessions;
    private final String serviceToken;

    public AdminAuthInterceptor(AdminSessionStore sessions, String serviceToken) {
        this.sessions = sessions;
        this.serviceToken = serviceToken == null ? "" : serviceToken;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        boolean gateway = checkServiceToken(request);
        request.setAttribute(GATEWAY, gateway);
        if (handler instanceof org.springframework.web.method.HandlerMethod method) {
            if (SkillPlatformRuntimeController.class.isAssignableFrom(method.getBeanType())) {
                if (gateway) return true;
                if (checkSessionCookie(request.getCookies())) {
                    response.setStatus(403);
                    return false;
                }
            } else if (SkillController.class.isAssignableFrom(method.getBeanType())) {
                response.setHeader("Cache-Control", "no-store");
                if (gateway && method.hasMethodAnnotation(GatewayList.class)) return true;
                if (checkSessionCookie(request.getCookies())) return true;
            } else if (gateway || checkSessionCookie(request.getCookies())) return true;
        } else if (gateway || checkSessionCookie(request.getCookies())) return true;
        response.setStatus(401);
        response.setContentType("application/json; charset=utf-8");
        response.getWriter().write("{\"error\":\"unauthorized\"}");
        return false;
    }

    private boolean checkServiceToken(HttpServletRequest request) {
        String given = request.getHeader(SERVICE_TOKEN_HEADER);
        // 先拒空：空 header 绝不等于任何配置 token（防 token 侧为空的静默开门）
        return !serviceToken.isBlank() && given != null && !given.isBlank() && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), serviceToken.getBytes(StandardCharsets.UTF_8));
    }

    /** 管理会话 cookie 校验：令牌由会话存储服务端判定(存在、未过期),注销即失效。 */
    private boolean checkSessionCookie(Cookie[] cookies) {
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (AdminController.COOKIE_NAME.equals(cookie.getName())
                    && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return sessions.validate(cookie.getValue());
            }
        }
        return false;
    }
}
