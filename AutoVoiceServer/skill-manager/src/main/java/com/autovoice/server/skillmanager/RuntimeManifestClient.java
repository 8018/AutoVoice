package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Compare every gateway's installed tool catalog to a single SQLite read. */
@Component
public class RuntimeManifestClient {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final OkHttpClient http = new OkHttpClient.Builder().followRedirects(false)
            .followSslRedirects(false).callTimeout(3, TimeUnit.SECONDS).build();
    private final SqliteSkillStore store;
    private final String token;
    private final Map<String,String> instances;

    public record Receipt(String instanceId,String state,String buildSha,long snapshotVersion,
                          String contentHash,String reason,long releaseSeq,String releaseId) {
        public Receipt(String instanceId,String state,String buildSha,long snapshotVersion,
                       String contentHash,String reason) {
            this(instanceId,state,buildSha,snapshotVersion,contentHash,reason,0,"");
        }
    }
    public record Status(String state,List<Receipt> instances) {}
    private record Expected(String prompt,List<SkillRecord> sources, RuntimeManifest platform, boolean revoked) {}
    private record Check(Status status, RuntimeManifest manifest) {}

    @Autowired
    public RuntimeManifestClient(SqliteSkillStore store, SkillProperties properties,
            @Value("${SKILL_RUNTIME_INSTANCES:}") String configured) {
        this(store, properties.serviceToken(), targets(configured,properties.gatewayWebhookUrl()));
    }

    RuntimeManifestClient(SqliteSkillStore store, String token, Map<String,String> instances) {
        this.store = store;
        this.token = token;
        this.instances = Collections.unmodifiableMap(new TreeMap<>(instances));
    }

    private static Map<String,String> targets(String configured,String fallback) {
        if (configured.isBlank()) return fallback.isBlank() ? Map.of() : Map.of("default",fallback);
        Map<String,String> result = new TreeMap<>();
        for (String entry : configured.split(",",-1)) {
            String[] target = entry.trim().split("=",2);
            if (target.length != 2 || !target[0].matches("[A-Za-z0-9_-]{1,64}") || target[1].isBlank()
                    || result.putIfAbsent(target[0],target[1]) != null)
                throw new IllegalArgumentException("Expected distinct id=url entries in SKILL_RUNTIME_INSTANCES");
        }
        return result;
    }

    public RuntimeManifest fetch(String instanceId) {
        String url = instances.get(instanceId);
        if (url == null || token == null || token.isBlank()) throw unavailable();
        try {
            var request = new Request.Builder().url(url.replaceAll("/+$","")+"/api/internal/skills/runtime")
                    .header(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, token).build();
            try (var response = http.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) throw unavailable();
                var payload = JSON.readTree(response.body().byteStream());
                RuntimeManifest manifest;
                if (payload.has("schemaVersion")) {
                    var version = payload.get("schemaVersion");
                    if (!version.isInt() || version.intValue() != RuntimeManifest.SCHEMA_VERSION) throw unavailable();
                    manifest = JSON.treeToValue(payload,RuntimeManifest.class);
                    if (!manifest.intact()) throw unavailable();
                } else {
                    manifest = JSON.treeToValue(payload,LegacyRuntimeManifest.class).project();
                }
                if (!instanceId.equals(manifest.instanceId())) throw unavailable();
                return manifest;
            }
        } catch (IOException | RuntimeException ignored) {
            throw unavailable();
        }
    }

    private Expected expected() {
        return store.transaction(() -> {
            var platform = RuntimePlatformFeed.verified(ReleaseSnapshots.view(new SkillPlatformStore(store)),
                    instanceIds());
            if (platform != null) return new Expected("", List.of(), platform.manifest(), platform.revoked());
            return new Expected(ConfigService.compose(store.getSetting("system_prompt").orElse(""),
                    store.getSetting("studio_prompt").orElse("")), store.findAll(true).stream()
                    .filter(s -> "llm".equals(s.scope())).sorted(Comparator.comparing(SkillRecord::id)).toList(),
                    null, false);
        });
    }

    private static String difference(RuntimeManifest actual, Expected desired) {
        if (actual.schemaVersion() != RuntimeManifest.SCHEMA_VERSION) return "legacy_manifest";
        if (actual.snapshotVersion() < 1 || actual.buildSha() == null || !actual.buildSha().matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}"))
            return "unknown_build_or_version";
        if ("revoked".equals(actual.lastRefreshStatus())) return "credential_revoked";
        if (!"ok".equals(actual.lastRefreshStatus())) return "refresh_incomplete";
        if (desired.revoked()) return "revocation_not_applied";
        if (desired.platform != null && desired.platform.managedForRuntime()) {
            if (actual.releaseSeq() != desired.platform.releaseSeq()
                    || !Objects.equals(actual.releaseId(), desired.platform.releaseId()))
                return "release_sequence_changed";
            if (!actual.contentHash().equals(desired.platform.contentHash())) return "candidate_digest_changed";
            if (!actual.skills().equals(desired.platform.skills())
                    || !actual.routes().equals(desired.platform.routes())
                    || !actual.grants().equals(desired.platform.grants()))
                return "skill_authorization_changed";
            return "";
        }
        if (!actual.validHashes(desired.prompt())) return "prompt_or_digest_changed";
        if (actual.sources().size() != desired.sources().size()) return "sources_changed";
        for (int i=0; i<actual.sources().size(); i++) {
            var active = actual.sources().get(i);
            var saved = desired.sources().get(i);
            if (!active.connected() || !active.id().equals(saved.id()) || active.revision()!=saved.updatedAt()
                    || !active.scope().equals(saved.scope()) || !Objects.equals(active.declarations(),saved.capabilities()))
                return "source_revision_changed";
        }
        if (actual.bindings().stream().anyMatch(b -> !"active".equals(b.status()))) return "binding_unavailable";
        return "";
    }

    private Check check() {
        Expected desired;
        try { desired = expected(); }
        catch (RuntimeException unavailable) {
            return new Check(new Status("unverified", instances.keySet().stream()
                    .map(id -> new Receipt(id, "unverified", "", 0, "", "projection_unavailable")).toList()), null);
        }
        var receipts = new ArrayList<Receipt>();
        RuntimeManifest first = null;
        int matched = 0;
        Set<String> hashes = new HashSet<>();
        for (String id : instances.keySet()) {
            try {
                var actual = fetch(id);
                String reason = difference(actual,desired);
                boolean active = reason.isEmpty();
                String state = active ? "active" : switch (reason) {
                    case "unknown_build_or_version", "legacy_manifest" -> "unverified";
                    default -> "pending";
                };
                receipts.add(new Receipt(id,state,actual.buildSha(),actual.snapshotVersion(),actual.contentHash(),reason,
                        actual.releaseSeq(),actual.releaseId()));
                if (active) matched++;
                hashes.add(actual.schemaVersion() + "/" + actual.contentHash());
                if (first == null) first = actual;
            } catch (RuntimeException ignored) {
                receipts.add(new Receipt(id,"unverified","",0,"","unreachable"));
            }
        }
        String state;
        if (first == null) state = "unverified";
        else if (hashes.size() > 1 || (matched > 0 && matched != instances.size())) state = "partial";
        else if (matched == instances.size()) state = "active";
        else if (receipts.stream().anyMatch(r -> r.state().equals("unverified"))) state = "unverified";
        else state = "pending";
        return new Check(new Status(state,List.copyOf(receipts)),first);
    }

    public Status status() { return check().status(); }

    public List<String> instanceIds() { return List.copyOf(instances.keySet()); }

    /** Raw receipt for one configured target; callers handle unreachable explicitly. */
    public Receipt receipt(String instanceId) {
        try {
            var actual = fetch(instanceId);
            boolean complete = "ok".equals(actual.lastRefreshStatus());
            return new Receipt(instanceId, complete ? "observed" : "pending", actual.buildSha(), actual.snapshotVersion(),
                    actual.contentHash(), complete ? "" : "refresh_incomplete", actual.releaseSeq(), actual.releaseId());
        } catch (RuntimeException unreachable) {
            return new Receipt(instanceId, "unverified", "", 0, "", "unreachable");
        }
    }

    public RuntimeManifest verified() {
        Check result = check();
        if (!"active".equals(result.status().state())) throw unavailable();
        return result.manifest();
    }

    // Catalog reads also support the very first binding on an empty installation.
    RuntimeManifest installation() {
        RuntimeManifest first = null;
        for (String id : instances.keySet()) {
            var manifest = fetch(id);
            if (manifest.schemaVersion() != RuntimeManifest.SCHEMA_VERSION
                    || manifest.snapshotVersion() < 1 || manifest.buildSha() == null
                    || !manifest.buildSha().matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) throw unavailable();
            if (first != null && (!Objects.equals(first.buildSha(),manifest.buildSha())
                    || !Objects.equals(first.capabilities(),manifest.capabilities())
                    || !Objects.equals(first.catalogHash(),manifest.catalogHash()))) throw unavailable();
            first = manifest;
        }
        if (first == null) throw unavailable();
        return first;
    }

    public List<CapabilityDescriptor> catalog() { return installation().capabilities(); }
    public List<RuntimeManifest.Binding> bindings() { return installation().bindings(); }
    public List<String> discoveredTools(String sourceId,String scope,long revision) {
        return installation().sources().stream()
                .filter(s -> s.connected() && sourceId.equals(s.id()) && scope.equals(s.scope()) && revision==s.revision())
                .flatMap(s -> s.tools().stream()).map(FunctionTool::name).toList();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Gateway runtime is not verified");
    }
}
