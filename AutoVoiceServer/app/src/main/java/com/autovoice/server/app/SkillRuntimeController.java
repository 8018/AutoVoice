package com.autovoice.server.app;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.RuntimeReceipt;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.SkillPlatformClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Authenticated read of a single publication. No discovery, model call or refresh. */
@RestController
public class SkillRuntimeController {
    private final McpSkillRegistry registry;
    private final String token, instance, build, provider;
    private final Map<String,Integer> policy;

    public SkillRuntimeController(McpSkillRegistry registry, String token, String instance, String build,
                                  String provider, NavigationSearchPolicy limits) {
        this.registry = registry;
        this.token = token;
        this.instance = instance;
        this.build = build;
        this.provider = provider;
        this.policy = Map.of("recallLimit",limits.recallLimit(),"detailLimit",limits.detailLimit(),
                "railLimit",limits.railLimit(),"referenceRadiusMeters",limits.referenceRadiusMeters(),
                "vehicleRadiusMeters",limits.vehicleRadiusMeters(),"minimumIntervalMs",limits.minimumIntervalMs(),
                "backoffMs",limits.backoffMs());
    }

    /** Use the running artifact rather than a checkout's current git branch. */
    public static String installedBuild() {
        return Build.SHA;
    }
    private static final class Build {
        private static final String SHA = detect();
        private static String detect() {
            var file = new ApplicationHome(AutoVoiceServerApplication.class).getSource();
            if (file != null && file.isFile()) {
                try (var in = Files.newInputStream(file.toPath())) {
                    var digest = MessageDigest.getInstance("SHA-256");
                    byte[] chunk = new byte[65536];
                    int n;
                    while ((n=in.read(chunk)) != -1) digest.update(chunk,0,n);
                    return HexFormat.of().formatHex(digest.digest());
                } catch (IOException | NoSuchAlgorithmException ignored) {
                    return "";
                }
            }
            return System.getenv().getOrDefault("AUTOVOICE_BUILD_SHA","");
        }
    }

    private boolean authenticated(HttpServletRequest request) {
        String given = request.getHeader(SkillPlatformClient.SERVICE_TOKEN_HEADER);
        return given != null && !given.isBlank() && token != null && !token.isBlank() && MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),given.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/api/internal/skills/revocations")
    public ResponseEntity<Map<String, Long>> revocations(HttpServletRequest request) {
        if (!authenticated(request)) return ResponseEntity.status(401).build();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(registry.acknowledgedRevocations());
    }

    @GetMapping("/api/internal/skills/runtime")
    public ResponseEntity<RuntimeManifest> get(HttpServletRequest request) {
        if (!authenticated(request)) return ResponseEntity.status(401).build();
        var receipt = RuntimeReceipt.from(registry.runtimeState(), instance, build, provider, policy,
                DeepSeekLlmProvider.MODEL);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(receipt);
    }
}
