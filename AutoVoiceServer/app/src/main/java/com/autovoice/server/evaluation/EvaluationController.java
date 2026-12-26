package com.autovoice.server.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.skill.EvaluationContract.Result;
import com.autovoice.server.contracts.skill.EvaluationContract.Run;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
final class EvaluationController {
    private final byte[] authorization;
    private final EvaluationRunner runner;

    EvaluationController(@Value("${AUTOVOICE_EVALUATION_TOKEN}") String token, EvaluationRunner runner) {
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.runner = runner;
    }

    private boolean authorized(String provided) {
        return provided!=null && MessageDigest.isEqual(authorization,provided.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/api/internal/evaluations/health")
    ResponseEntity<java.util.Map<String,String>> health(@RequestHeader(value="Authorization",required=false) String provided) {
        if (!authorized(provided)) return ResponseEntity.status(401).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(java.util.Map.of("buildSha",
                com.autovoice.server.app.SkillRuntimeController.installedBuild()));
    }

    @PostMapping("/api/internal/evaluations/run")
    ResponseEntity<Result<JsonNode>> run(@RequestHeader(value = "Authorization", required = false) String provided,
                               @RequestBody Run<JsonNode> request) {
        if (!authorized(provided))
            return ResponseEntity.status(401).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runner.run(request));
    }
}
