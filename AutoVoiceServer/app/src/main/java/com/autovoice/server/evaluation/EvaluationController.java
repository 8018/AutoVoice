package com.autovoice.server.evaluation;

import com.autovoice.server.contracts.EvaluationContract.Result;
import com.autovoice.server.contracts.EvaluationContract.Run;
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

    @PostMapping("/api/internal/evaluations/run")
    ResponseEntity<Result> run(@RequestHeader(value = "Authorization", required = false) String provided,
                               @RequestBody Run request) {
        if (provided == null || !MessageDigest.isEqual(authorization,provided.getBytes(StandardCharsets.UTF_8)))
            return ResponseEntity.status(401).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runner.run(request));
    }
}
