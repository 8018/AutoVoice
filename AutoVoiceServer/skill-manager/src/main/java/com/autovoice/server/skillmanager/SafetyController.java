package com.autovoice.server.skillmanager;

import com.autovoice.server.safety.SafetyEngine;
import com.autovoice.server.safety.SafetyPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** The studio interceptor requires an admin session. Only the runtime read endpoint accepts a service token. */
@RestController
public class SafetyController {
    private static final String ADMIN = "/api/admin/studio/content-safety";
    private final SafetyPolicyStore store;

    public SafetyController(SafetyPolicyStore store) { this.store = store; }

    @GetMapping("/api/config/content-safety")
    public ResponseEntity<SafetyPolicy> runtime() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.current());
    }

    @GetMapping(ADMIN)
    public ResponseEntity<SafetyPolicyStore.Workspace> workspace() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.workspace());
    }

    @PutMapping(ADMIN)
    public SafetyPolicyStore.Workspace publish(@RequestBody JsonNode body) {
        var policy = SafetyPolicy.parse(body.toString());
        return store.publish(policy.version(), policy, null);
    }

    @PostMapping(ADMIN + "/rollback")
    public SafetyPolicyStore.Workspace rollback(@RequestBody JsonNode body) {
        var version = body.path("version");
        var target = body.path("target");
        if (body.size() != 2 || !version.isIntegralNumber() || !version.canConvertToLong()
                || !target.isIntegralNumber() || !target.canConvertToLong()
                || target.longValue() < 0 || target.longValue() >= version.longValue())
            throw new IllegalArgumentException();
        return store.publish(version.longValue(), store.read(target.longValue()), target.longValue());
    }

    @PostMapping(ADMIN + "/preview")
    public SafetyEngine.Decision preview(@RequestBody JsonNode body) {
        String text = body.path("text").textValue();
        if (text == null || text.isBlank() || text.length() > 4096) throw new IllegalArgumentException();
        return new SafetyEngine(SafetyPolicy.parse(body.path("policy").toString())).review(text);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public void invalid() {}

    @ExceptionHandler(SafetyPolicyStore.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void conflict() {}
}
