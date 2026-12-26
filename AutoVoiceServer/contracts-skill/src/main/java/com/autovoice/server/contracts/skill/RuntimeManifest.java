package com.autovoice.server.contracts.skill;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Internal, credential-free description of a single published business-tool snapshot. */
public record RuntimeManifest(int schemaVersion, String instanceId, String buildSha, long snapshotVersion, long publishedAt,
        String lastRefreshStatus, String promptHash, String chatPromptHash, String modelHash, String policyHash,
        String catalogHash, String contentHash, List<Source> sources, List<Source> chatSources,
        List<Skill> skills, List<SkillRoute> routes, List<SkillGrant> grants,
        List<CapabilityDescriptor> capabilities, List<Binding> bindings,
        String searchProvider, Map<String,Integer> policy, String model, long releaseSeq, String releaseId) {
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @com.fasterxml.jackson.annotation.JacksonAnnotationsInside
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    @interface OmitNull {}

    public static final int SCHEMA_VERSION = 3;
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public record Source(String id, long revision, String scope, List<String> declarations,
                         List<FunctionTool> tools, boolean connected, List<String> features,
                         @OmitNull
                         String kind) {
        public Source {
            declarations = declarations == null ? null : List.copyOf(declarations);
            tools = List.copyOf(tools);
            if (features.stream().anyMatch(feature -> !feature.matches("[a-z][a-z0-9_.-]{0,95}"))
                    || features.stream().distinct().count() != features.size()) {
                throw new IllegalArgumentException("Invalid or repeated capability feature");
            }
            features = features.stream().sorted().toList();
            String normalizedKind = kind == null ? "" : kind.strip().toLowerCase();
            if (normalizedKind.isEmpty() || "mcp".equals(normalizedKind)) {
                kind = null;
            } else if ("device_action".equals(normalizedKind)) {
                kind = "device_action";
            } else {
                throw new IllegalArgumentException("Unsupported source kind: " + kind);
            }
        }
        public Source(String id, long revision, String scope, List<String> declarations,
                      List<FunctionTool> tools, boolean connected, List<String> features) {
            this(id, revision, scope, declarations, tools, connected, features, null);
        }
        public Source(String id, long revision, String scope, List<String> declarations,
                      List<FunctionTool> tools, boolean connected) {
            this(id, revision, scope, declarations, tools, connected, List.of(), null);
        }
        public String effectiveKind() { return kind == null ? "mcp" : kind; }
    }
    public record Binding(String sourceId,String scope,String capability,String toolName,
                          String status,List<String> missingTools,List<String> internalTools) {
        public Binding {
            missingTools = List.copyOf(missingTools);
            internalTools = internalTools.stream().sorted().toList();
        }
        public Binding(String sourceId,String scope,String capability,String toolName,
                       String status,List<String> missingTools) {
            this(sourceId,scope,capability,toolName,status,missingTools,List.of());
        }
    }

    /** Immutable reference to one tool revision. */
    public record SkillTool(String sourceId, String toolName, long toolRevision) {
        public String key() { return sourceId + "/" + toolName; }
    }

    /** One active configurable skill revision. Built-in code abilities are declared read-only. */
    public record Skill(String id, long revision, String range, String name, String instructions,
                        List<SkillTool> bindings, boolean builtin,
                        @OmitNull
                        SkillRouter.RoutingSpec routing) {
        public Skill {
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
            instructions = instructions == null ? "" : instructions;
            range = range == null ? "" : range;
            routing = routing == null || routing.isEmpty() ? null : routing;
        }
        public Skill(String id, long revision, String range, String name, String instructions,
                     List<SkillTool> bindings, boolean builtin) {
            this(id, revision, range, name, instructions, bindings, builtin, null);
        }
        public String scope() { return "chat".equals(range) ? "chat" : "llm"; }
        public SkillRouter.RoutingSpec effectiveRouting() {
            return routing == null ? SkillRouter.RoutingSpec.EMPTY : routing;
        }
    }

    /** Range -> active skill mapping owned by the server. */
    public record SkillRoute(String range, String skillId, long skillRevision) {}

    /** Exact tool intersection authorized for one skill and its bound source revisions. */
    public record SkillGrant(String skillId, String range, List<SkillTool> tools) {
        public SkillGrant {
            tools = tools == null ? List.of() : List.copyOf(tools);
        }
        public boolean allows(String sourceId, String toolName) {
            return tools.stream().anyMatch(t -> t.sourceId().equals(sourceId) && t.toolName().equals(toolName));
        }
        public java.util.Optional<SkillTool> find(String sourceId, String toolName) {
            return tools.stream().filter(t -> t.sourceId().equals(sourceId) && t.toolName().equals(toolName)).findFirst();
        }
    }

    public RuntimeManifest {
        if (schemaVersion != SCHEMA_VERSION && schemaVersion != 2 && schemaVersion != 1) {
            throw new IllegalArgumentException("Unsupported manifest schema");
        }
        sources = sources == null ? List.of() : List.copyOf(sources);
        chatSources = chatSources == null ? List.of() : List.copyOf(chatSources);
        skills = skills == null ? List.of() : List.copyOf(skills);
        routes = routes == null ? List.of() : List.copyOf(routes);
        grants = grants == null ? List.of() : List.copyOf(grants);
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        bindings = bindings == null ? List.of() : List.copyOf(bindings);
        policy = policy == null ? Map.of() : Map.copyOf(policy);
        chatPromptHash = chatPromptHash == null ? "" : chatPromptHash;
        releaseId = releaseId == null ? "" : releaseId;
    }

    /** Legacy v1/v2 shape used by read-only compatibility tests. */
    public RuntimeManifest(int schemaVersion, String instanceId, String buildSha, long snapshotVersion,
                           long publishedAt, String lastRefreshStatus, String promptHash, String modelHash,
                           String policyHash, String catalogHash, String contentHash, List<Source> sources,
                           List<CapabilityDescriptor> capabilities, List<Binding> bindings,
                           String searchProvider, Map<String,Integer> policy, String model) {
        this(schemaVersion, instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus,
                promptHash, "", modelHash, policyHash, catalogHash, contentHash, sources, List.of(),
                List.of(), List.of(), List.of(), capabilities, bindings, searchProvider, policy, model, 0, "");
    }

    public static RuntimeManifest create(String instanceId,String buildSha,long snapshotVersion,long publishedAt,
            String lastRefreshStatus,String prompt,List<Source> sources,List<CapabilityDescriptor> capabilities,
            List<Binding> bindings,String searchProvider,Map<String,Integer> policy,String model) {
        return create(instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus, prompt, "",
                sources, List.of(), List.of(), List.of(), List.of(), capabilities, bindings,
                searchProvider, policy, model, 0, "");
    }

    public static RuntimeManifest create(String instanceId, String buildSha, long snapshotVersion, long publishedAt,
            String lastRefreshStatus, String prompt, String chatPrompt,
            List<Source> sources, List<Source> chatSources, List<Skill> skills,
            List<SkillRoute> routes, List<SkillGrant> grants,
            List<CapabilityDescriptor> capabilities, List<Binding> bindings,
            String searchProvider, Map<String,Integer> policy, String model, long releaseSeq, String releaseId) {
        sources = sources == null ? List.of() : List.copyOf(sources);
        chatSources = chatSources == null ? List.of() : List.copyOf(chatSources);
        skills = skills == null ? List.of() : List.copyOf(skills);
        routes = routes == null ? List.of() : List.copyOf(routes);
        grants = grants == null ? List.of() : List.copyOf(grants);
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        bindings = bindings == null ? List.of() : List.copyOf(bindings);
        String promptHash = sha256(prompt == null ? "" : prompt);
        String chatPromptHash = sha256(chatPrompt == null ? "" : chatPrompt);
        String modelHash = sha256(model);
        String policyHash = digest(List.of(searchProvider, policy == null ? Map.of() : policy));
        String catalogHash = digest(List.of(SCHEMA_VERSION, sources, chatSources, skills, routes, grants,
                capabilities, bindings));
        String contentHash = digest(List.of(buildSha, promptHash, chatPromptHash, modelHash, policyHash, catalogHash));
        return new RuntimeManifest(SCHEMA_VERSION, instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus,
                promptHash, chatPromptHash, modelHash, policyHash, catalogHash, contentHash,
                sources, chatSources, skills, routes, grants, capabilities, bindings,
                searchProvider, policy == null ? Map.of() : policy, model, releaseSeq, releaseId);
    }

    public RuntimeManifest withPrompt(String prompt) {
        if (schemaVersion != SCHEMA_VERSION) throw new IllegalStateException("Cannot promote a legacy manifest");
        return withHashes(sha256(prompt == null ? "" : prompt), chatPromptHash);
    }

    public RuntimeManifest withChatPrompt(String chatPrompt) {
        if (schemaVersion != SCHEMA_VERSION) throw new IllegalStateException("Cannot promote a legacy manifest");
        return withHashes(promptHash, sha256(chatPrompt == null ? "" : chatPrompt));
    }

    private RuntimeManifest withHashes(String newPromptHash, String newChatPromptHash) {
        String content = digest(List.of(buildSha, newPromptHash, newChatPromptHash, modelHash, policyHash, catalogHash));
        return new RuntimeManifest(SCHEMA_VERSION, instanceId, buildSha, snapshotVersion, publishedAt,
                lastRefreshStatus, newPromptHash, newChatPromptHash, modelHash, policyHash, catalogHash, content,
                sources, chatSources, skills, routes, grants, capabilities, bindings, searchProvider, policy, model,
                releaseSeq, releaseId);
    }

    public RuntimeManifest withRelease(long seq, String id) {
        if (schemaVersion != SCHEMA_VERSION) throw new IllegalStateException("Cannot promote a legacy manifest");
        return new RuntimeManifest(schemaVersion, instanceId, buildSha, snapshotVersion, publishedAt,
                lastRefreshStatus, promptHash, chatPromptHash, modelHash, policyHash, catalogHash, contentHash,
                sources, chatSources, skills, routes, grants, capabilities, bindings, searchProvider, policy, model,
                seq, id == null ? "" : id);
    }

    /** Managed evaluation also covers the initial baseline and removal of the last skill. */
    public boolean managedForRuntime() {
        return schemaVersion == SCHEMA_VERSION && (releaseSeq > 0 || !skills.isEmpty() || !routes.isEmpty()
                || ("manager".equals(instanceId) && !releaseId.isBlank()));
    }

    public boolean validHashes(String prompt) {
        if (schemaVersion != SCHEMA_VERSION) return false;
        return equals(withPrompt(prompt));
    }

    public boolean validAllHashes(String prompt, String chatPrompt) {
        if (schemaVersion != SCHEMA_VERSION) return false;
        return equals(withHashes(sha256(prompt == null ? "" : prompt), sha256(chatPrompt == null ? "" : chatPrompt)));
    }

    /** Verifies the immutable publication even when the caller has no access to the prompt. */
    public boolean intact() {
        return schemaVersion == SCHEMA_VERSION && sha256(model).equals(modelHash)
                && digest(List.of(searchProvider,policy)).equals(policyHash)
                && digest(List.of(schemaVersion,sources,chatSources,skills,routes,grants,capabilities,bindings)).equals(catalogHash)
                && digest(List.of(buildSha,promptHash,chatPromptHash,modelHash,policyHash,catalogHash)).equals(contentHash);
    }

    private static String digest(Object value) {
        try { return sha256(JSON.writeValueAsString(value)); }
        catch (IOException error) { throw new IllegalArgumentException("Cannot fingerprint runtime",error); }
    }
    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
