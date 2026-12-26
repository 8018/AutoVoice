package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Grants exist only during one live evaluation. A fixture can never create a grant. */
@RestController
public final class ReadOnlyToolPolicy {
    static final List<String> DEFAULT_ALLOWED_URL_PREFIXES = List.of(
            "http://127.0.0.1:8093/mcp/web-search",
            "http://127.0.0.1:8093/mcp/datetime",
            "https://mcp.amap.com/mcp");

    private final String token;
    private final SqliteSkillStore store;
    private final McpDiscoveryClient discovery;
    private final List<URI> allowedPrefixes;
    private final Map<String,Map<String,SkillRecord>> active = new ConcurrentHashMap<>();

    public ReadOnlyToolPolicy(SqliteSkillStore store, McpDiscoveryClient discovery,
            @Value("${AUTOVOICE_EVALUATION_TOKEN:}") String token) {
        this(store, discovery, token, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ReadOnlyToolPolicy(SqliteSkillStore store, McpDiscoveryClient discovery,
            @Value("${AUTOVOICE_EVALUATION_TOKEN:}") String token,
            @Value("${AUTOVOICE_EVALUATION_READONLY_URL_PREFIXES:}") String configuredPrefixes) {
        this.store = store;
        this.discovery = discovery;
        this.token = token;
        this.allowedPrefixes = parsePrefixes(configuredPrefixes);
    }

    private static List<URI> parsePrefixes(String configured) {
        List<String> raw = configured == null || configured.isBlank()
                ? DEFAULT_ALLOWED_URL_PREFIXES
                : Arrays.stream(configured.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        var out = new ArrayList<URI>();
        for (String entry : raw) {
            try {
                URI uri = URI.create(entry);
                if (uri.getScheme() == null || uri.getRawAuthority() == null
                        || uri.getRawUserInfo() != null || uri.getRawFragment() != null) continue;
                out.add(uri);
            } catch (IllegalArgumentException ignored) { }
        }
        return List.copyOf(out);
    }

    static boolean approved(SkillRecord source, String name) throws IOException {
        return approved(source, name, parsePrefixes(""));
    }

    boolean isApproved(SkillRecord source, String name) throws IOException {
        return approved(source, name, allowedPrefixes);
    }

    static boolean approved(SkillRecord source, String name, List<URI> prefixes) throws IOException {
        if (source == null || !source.enabled() || !"llm".equals(source.scope())
                || source.mcpUrl() == null || source.mcpUrl().isBlank()) return false;
        URI uri;
        try { uri = URI.create(source.mcpUrl()); }
        catch (IllegalArgumentException bad) { return false; }
        if (uri.getRawFragment() != null || uri.getRawUserInfo() != null) return false;
        boolean endpoint = prefixes.stream().anyMatch(prefix -> matchesPrefix(uri, prefix));
        if (!endpoint) return false;
        int matches = 0;
        for (var tool : StudioStore.JSON.readTree(source.toolsJson())) {
            if (!name.equals(tool.path("name").asText())) continue;
            if (!tool.path("enabled").isBoolean() || !tool.path("enabled").asBoolean()
                    || !tool.path("readOnly").isBoolean() || !tool.path("readOnly").asBoolean()
                    || tool.path("approvedOperation").asBoolean(false)) return false;
            matches++;
        }
        return matches == 1;
    }

    private static boolean matchesPrefix(URI actual, URI prefix) {
        if (!Objects.equals(prefix.getScheme(), actual.getScheme())
                || !Objects.equals(prefix.getRawAuthority(), actual.getRawAuthority())) {
            return false;
        }
        String p = prefix.getRawPath() == null ? "" : prefix.getRawPath();
        String a = actual.getRawPath() == null ? "" : actual.getRawPath();
        if (p.isEmpty() || "/".equals(p)) return true;
        if (a.equals(p)) return true;
        String boundary = p.endsWith("/") ? p : p + "/";
        return a.startsWith(boundary);
    }

    Set<String> open(String runId, RuntimeManifest manifest, Set<String> forbidden) throws IOException {
        Map<String,SkillRecord> grants = new HashMap<>();
        for (var source:manifest.sources()) {
            if (!source.connected() || !"llm".equals(source.scope())) continue;
            var record=store.findById(source.id());
            if (record==null || record.updatedAt()!=source.revision()) continue;
            for (var t:source.tools()) {
                String key=source.id()+"/"+t.name();
                if (t.executionTraits().readOnly() && !forbidden.contains(t.name()) && !forbidden.contains(key)
                        && isApproved(record,t.name())) grants.put(key,record);
            }
        }
        active.put(runId,Map.copyOf(grants));
        return Set.copyOf(grants.keySet());
    }

    void close(String runId) { active.remove(runId); }

    @PostMapping("/api/internal/evaluations/read")
    public ReadResult read(@RequestHeader(value="Authorization",defaultValue="") String auth,@RequestBody Read<JsonNode> request) {
        if (token.isBlank() || !MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),
                auth.getBytes(StandardCharsets.UTF_8))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (request.runId()==null || request.arguments()==null || !request.arguments().isObject()) throw forbidden();
        var source=active.getOrDefault(request.runId(),Map.of()).get(request.source()+"/"+request.name());
        if (source==null || !source.id().equals(request.source()) || !source.equals(store.findById(request.source())))
            throw forbidden();
        try {
            var result=discovery.read(source,request.name(),request.arguments());
            return new ReadResult(result.content(),result.error());
        } catch (IOException | RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Read failed");
        }
    }
    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,"No active read grant");
    }
}
