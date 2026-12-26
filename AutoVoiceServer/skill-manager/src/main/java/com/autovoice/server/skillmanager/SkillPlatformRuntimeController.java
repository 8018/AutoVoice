package com.autovoice.server.skillmanager;

import com.autovoice.server.skillmcp.PlatformConfig;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Service-token runtime projection; authenticated by AdminAuthInterceptor /api/skills/** rule. */
@RestController
public class SkillPlatformRuntimeController {
    private final SkillPlatformService service;

    public SkillPlatformRuntimeController(SkillPlatformService service) { this.service = service; }

    @GetMapping("/api/skills/runtime/revocations")
    public ResponseEntity<java.util.Map<String, Long>> revocations() {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(service.revocations());
    }

    @GetMapping("/api/skills/platform-config")
    public ResponseEntity<PlatformConfig> platformConfig() {
        var config = service.runtimePlatformConfig();
        return config == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(config);
    }
}
