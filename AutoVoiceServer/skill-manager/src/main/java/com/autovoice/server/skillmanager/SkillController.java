package com.autovoice.server.skillmanager;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * skill 管理 + 网关拉取 API。鉴权由 AdminAuthInterceptor 统一做；
 * 视图区分：?enabled=true（service token）→ 网关视图明文；否则管理端视图掩码。
 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {

    private static final Logger LOG = LoggerFactory.getLogger(SkillController.class);

    private final SkillService service;
    private final SqliteSkillStore store;
    private final McpDiscoveryClient discovery;
    private final boolean legacyWritesEnabled;

    public SkillController(SkillService service, SqliteSkillStore store, McpDiscoveryClient discovery,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${autovoice.skill-manager.legacy-writes-enabled:false}") boolean legacyWritesEnabled) {
        this.service = service;
        this.store = store;
        this.discovery = discovery;
        this.legacyWritesEnabled = legacyWritesEnabled;
    }

    private static boolean legacyWritesDisabled(boolean enabled) {
        return !enabled;
    }

    private static LegacyWriteClosed legacyClosed() {
        return new LegacyWriteClosed();
    }

    @GetMapping
    @AdminAuthInterceptor.GatewayList
    public List<SkillResponse> list(@RequestParam(value = "enabled", required = false) Boolean enabled,
                                    HttpServletRequest request) {
        boolean gateway = request != null && Boolean.TRUE.equals(request.getAttribute(AdminAuthInterceptor.GATEWAY));
        if (gateway && !Boolean.TRUE.equals(enabled))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "网关仅可读取已启用的发布视图");
        var rows = service.list(gateway, legacyWritesEnabled);
        if (!gateway && Boolean.TRUE.equals(enabled)) return rows.stream().filter(SkillResponse::enabled).toList();
        return rows;
    }

    @GetMapping("/{id}")
    public ResponseEntity<SkillResponse> get(@PathVariable String id) {
        SkillResponse r = service.get(id, false);
        return r == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(r);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> invalidBinding(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @PostMapping
    public ResponseEntity<SkillResponse> create(@RequestBody SkillRequest req) {
        if (legacyWritesDisabled(legacyWritesEnabled)) throw legacyClosed();
        if (req.id() == null || req.id().isBlank() || !req.id().matches("[a-zA-Z0-9._-]+")) {
            return ResponseEntity.badRequest().build();
        }
        if (service.exists(req.id())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        if (!validScope(req.scope())) return ResponseEntity.badRequest().build();
        return ResponseEntity.ok(service.create(req));
    }

    @PutMapping("/{id}")
    public ResponseEntity<SkillResponse> update(@PathVariable String id, @RequestBody SkillRequest req) {
        if (legacyWritesDisabled(legacyWritesEnabled)) throw legacyClosed();
        if (!service.exists(id)) {
            return ResponseEntity.notFound().build();
        }
        if (!validScope(req.scope())) return ResponseEntity.badRequest().build();
        return ResponseEntity.ok(service.update(id, req));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        if (legacyWritesDisabled(legacyWritesEnabled)) throw legacyClosed();
        if (!service.exists(id)) {
            return ResponseEntity.notFound().build();
        }
        service.delete(id);
        return ResponseEntity.ok().build();
    }

    @PatchMapping("/{id}/enabled")
    public ResponseEntity<SkillResponse> setEnabled(@PathVariable String id,
                                                    @RequestBody EnableRequest req) {
        if (legacyWritesDisabled(legacyWritesEnabled)) throw legacyClosed();
        if (!service.exists(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(service.setEnabled(id, req.enabled()));
    }

    /** 发现工具（用保存的配置；body 可选覆盖 mcpUrl/authHeader/authValue），不落库。 */
    @PostMapping("/{id}/discover")
    public ResponseEntity<List<ToolInfo>> discover(@PathVariable String id,
                                                   @RequestBody(required = false) DiscoverOverride body) {
        SkillRecord r = store.findById(id);
        if (r == null) {
            return ResponseEntity.notFound().build();
        }
        if (new SkillPlatformStore(store).revocationWatermarks().containsKey(id))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已撤销连接请在平台重新发现");
        String mcpUrl = body != null && body.mcpUrl() != null ? body.mcpUrl() : r.mcpUrl();
        String authHeader = body != null && body.authHeader() != null ? body.authHeader() : r.authHeader();
        String authValue = body != null && body.authValue() != null ? body.authValue() : r.authValue();
        if (com.autovoice.server.skillmcp.EndpointCredentials.query(authHeader))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "查询参数凭据请使用平台工具发现");
        mcpUrl = ConnectionSecrets.restore(mcpUrl, r.mcpUrl());
        ConnectionSecrets.requireExplicitChange(mcpUrl, authHeader, authValue, r.mcpUrl(), r.authHeader(), r.authValue());
        try {
            return ResponseEntity.ok(discovery.discover(mcpUrl, authHeader, authValue));
        } catch (Exception e) {
            LOG.warn("discover failed for skill {}", id);
            return ResponseEntity.badRequest().body(null);
        }
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(LegacyWriteClosed.class)
    public ResponseEntity<Map<String, String>> legacyClosedError(LegacyWriteClosed closed) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "旧写入口已关闭，请通过技能平台候选流程提交并确认发布"));
    }

    static final class LegacyWriteClosed extends RuntimeException {}

    public record EnableRequest(boolean enabled) {}

    public record DiscoverOverride(String mcpUrl, String authHeader, String authValue) {}

    private static boolean validScope(String scope) {
        return scope == null || scope.isBlank() || "llm".equals(scope) || "chat".equals(scope);
    }
}
