package com.autovoice.server.skillmanager;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台级配置：system prompt。GET 供网关拉取（admin cookie 或 service token）；
 * PUT 仅管理端（admin cookie），保存后经 ConfigService 触发 webhook 推网关刷新。
 */
@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final ConfigService service;
    private final AdminSessionStore sessions;
    private final boolean legacyWritesEnabled;

    public ConfigController(ConfigService service, SkillProperties props, AdminSessionStore sessions) {
        this.service = service;
        this.sessions = sessions;
        this.legacyWritesEnabled = props != null && props.legacyWritesEnabled();
    }

    private static boolean closed(boolean enabled) { return !enabled; }

    @GetMapping("/system-prompt")
    public Map<String, String> getSystemPrompt(HttpServletRequest request) {
        boolean gateway = Boolean.TRUE.equals(request.getAttribute(AdminAuthInterceptor.GATEWAY));
        return Map.of("value", gateway ? service.gatewayPrompt() : service.getSystemPrompt());
    }

    @PutMapping("/system-prompt")
    public ResponseEntity<Map<String, String>> putSystemPrompt(HttpServletRequest request,
                                                               @RequestBody PromptRequest body) {
        // 写操作仅管理端：service token（内部网关 token）无写权
        if (!hasAdminCookie(request)) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        // 契约是 {"value":"..."}（空串合法=显式恢复默认）；缺失/null 视为笔误或恶意请求，拒绝而非静默清空
        if (closed(legacyWritesEnabled)) return ResponseEntity.status(409).body(Map.of("error", "旧写入口已关闭，请通过技能平台提示词候选流程提交并确认发布"));
        if (body.value() == null) return ResponseEntity.status(400).body(Map.of("error", "missing value field"));
        String value = body.value();
        service.setSystemPrompt(value);
        return ResponseEntity.ok(Map.of("value", service.getSystemPrompt()));
    }

    @GetMapping("/chat-system-prompt")
    public Map<String, String> getChatSystemPrompt() {
        return Map.of("value", service.getChatSystemPrompt());
    }

    @PutMapping("/chat-system-prompt")
    public ResponseEntity<Map<String, String>> putChatSystemPrompt(HttpServletRequest request,
                                                                   @RequestBody PromptRequest body) {
        if (!hasAdminCookie(request)) {
            return ResponseEntity.status(401).body(Map.of("error", "unauthorized"));
        }
        if (closed(legacyWritesEnabled)) return ResponseEntity.status(409).body(Map.of("error", "旧写入口已关闭，请通过技能平台提示词候选流程提交并确认发布"));
        if (body.value() == null) {
            return ResponseEntity.status(400).body(Map.of("error", "missing value field"));
        }
        service.setChatSystemPrompt(body.value());
        return ResponseEntity.ok(Map.of("value", service.getChatSystemPrompt()));
    }

    public record PromptRequest(String value) {}

    private boolean hasAdminCookie(HttpServletRequest request) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (jakarta.servlet.http.Cookie cookie : cookies) {
            if (AdminController.COOKIE_NAME.equals(cookie.getName())
                    && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return sessions.validate(cookie.getValue());
            }
        }
        return false;
    }
}
