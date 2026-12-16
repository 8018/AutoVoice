package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.EvaluationContract.*;
import com.autovoice.server.contracts.RuntimeManifest;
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
    private final String token;
    private final SqliteSkillStore store;
    private final McpDiscoveryClient discovery;
    private final Map<String,Map<String,SkillRecord>> active = new ConcurrentHashMap<>();

    public ReadOnlyToolPolicy(SqliteSkillStore store, McpDiscoveryClient discovery,
            @Value("${AUTOVOICE_EVALUATION_TOKEN:}") String token) {
        this.store=store;
        this.discovery=discovery;
        this.token=token;
    }

    static boolean approved(SkillRecord source,String name) throws IOException {
        if (source==null || !source.enabled() || !"llm".equals(source.scope())) return false;
        URI uri=URI.create(source.mcpUrl());
        boolean endpoint = switch(name) {
            case "web_search" -> source.id().equals("builtin-web-search")
                    && source.mcpUrl().equals("http://127.0.0.1:8093/mcp/web-search");
            case "get_current_datetime" -> source.id().equals("builtin-datetime")
                    && source.mcpUrl().equals("http://127.0.0.1:8093/mcp/datetime");
            case "maps_weather" -> source.id().equals("amap-maps") && "https".equals(uri.getScheme())
                    && "mcp.amap.com".equals(uri.getRawAuthority()) && "/mcp".equals(uri.getRawPath())
                    && uri.getRawFragment()==null;
            default -> false;
        };
        if (!endpoint) return false;
        int matches=0;
        for (var tool:StudioStore.JSON.readTree(source.toolsJson())) {
            if (!name.equals(tool.path("name").asText())) continue;
            if (!tool.path("enabled").isBoolean() || !tool.path("enabled").asBoolean()
                    || !tool.path("readOnly").isBoolean() || !tool.path("readOnly").asBoolean()) return false;
            matches++;
        }
        return matches==1;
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
                        && approved(record,t.name())) grants.put(key,record);
            }
        }
        active.put(runId,Map.copyOf(grants));
        return Set.copyOf(grants.keySet());
    }

    void close(String runId) { active.remove(runId); }

    @PostMapping("/api/internal/evaluations/read")
    public ReadResult read(@RequestHeader(value="Authorization",defaultValue="") String auth,@RequestBody Read request) {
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
