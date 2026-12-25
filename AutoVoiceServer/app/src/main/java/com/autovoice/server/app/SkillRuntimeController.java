package com.autovoice.server.app;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.ToolCapability;
import com.autovoice.server.contracts.FunctionTool;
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
import java.util.ArrayList;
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

    @GetMapping("/api/internal/skills/runtime")
    public ResponseEntity<RuntimeManifest> get(HttpServletRequest request) {
        String given = request.getHeader(SkillPlatformClient.SERVICE_TOKEN_HEADER);
        if (given == null || given.isBlank() || token == null || token.isBlank() || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),given.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).build();
        }
        var state = registry.runtimeState();
        var sources = new ArrayList<RuntimeManifest.Source>();
        var bindings = new ArrayList<RuntimeManifest.Binding>();
        for (var source : state.sources()) {
            var features = new java.util.TreeSet<String>();
            for (var capability : state.capabilities()) {
                if (!capability.accepts(source.id(),source.scope(),source.declarations())) continue;
                var binding = state.bound().get(capability.name());
                if (binding != null) features.addAll(binding.features());
                var missing = capability.descriptor().missingTools(source.tools().stream().map(FunctionTool::name).toList());
                boolean ready = binding != null && binding.tool().isPresent();
                bindings.add(new RuntimeManifest.Binding(source.id(),source.scope(),capability.name(),
                        capability.toolName(),ready ? "active" : "missing_tools",missing,
                        binding == null ? java.util.List.of() : java.util.List.copyOf(binding.internalTools())));
            }
            var sortedTools = source.tools().stream().sorted(java.util.Comparator.comparing(FunctionTool::name)).toList();
            sources.add(new RuntimeManifest.Source(source.id(),source.revision(),source.scope(),source.declarations(),
                    sortedTools,source.connected(),java.util.List.copyOf(features)));
        }
        sources.sort(java.util.Comparator.comparing(RuntimeManifest.Source::id));
        var platform = registry.platformConfig();
        String prompt = platform.managed() ? platform.businessPrompt() : state.systemPrompt();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(RuntimeManifest.create(instance,build,state.version(),state.createdAtMs(),state.status(),
                        prompt, platform.managed() ? platform.chatPrompt() : "",
                        sources, platform.chatSources(), platform.skills(), platform.routes(), platform.grants(),
                        state.capabilities().stream().map(ToolCapability::descriptor).toList(),
                        bindings,provider,policy,DeepSeekLlmProvider.MODEL,
                        platform.releaseSeq(), platform.releaseId()));
    }
}
