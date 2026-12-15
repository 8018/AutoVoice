package com.autovoice.server.contracts;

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
        String lastRefreshStatus, String promptHash, String modelHash, String policyHash, String catalogHash,
        String contentHash, List<Source> sources, List<CapabilityDescriptor> capabilities, List<Binding> bindings,
        String searchProvider, Map<String,Integer> policy, String model) {
    public static final int SCHEMA_VERSION = 2;
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public record Source(String id, long revision, String scope, List<String> declarations,
                         List<FunctionTool> tools, boolean connected, List<String> features) {
        public Source {
            declarations = declarations == null ? null : List.copyOf(declarations);
            tools = List.copyOf(tools);
            if (features.stream().anyMatch(feature -> !feature.matches("[a-z][a-z0-9_.-]{0,95}"))
                    || features.stream().distinct().count() != features.size()) {
                throw new IllegalArgumentException("Invalid or repeated capability feature");
            }
            features = features.stream().sorted().toList();
        }
        public Source(String id, long revision, String scope, List<String> declarations,
                      List<FunctionTool> tools, boolean connected) {
            this(id,revision,scope,declarations,tools,connected,List.of());
        }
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
    public RuntimeManifest {
        if (schemaVersion != SCHEMA_VERSION && schemaVersion != 1) {
            throw new IllegalArgumentException("Unsupported manifest schema");
        }
        sources = List.copyOf(sources);
        capabilities = List.copyOf(capabilities);
        bindings = List.copyOf(bindings);
        policy = Map.copyOf(policy);
    }
    public static RuntimeManifest create(String instanceId,String buildSha,long snapshotVersion,long publishedAt,
            String lastRefreshStatus,String prompt,List<Source> sources,List<CapabilityDescriptor> capabilities,
            List<Binding> bindings,String searchProvider,Map<String,Integer> policy,String model) {
        String promptHash = sha256(prompt);
        String modelHash = sha256(model);
        String policyHash = digest(List.of(searchProvider, policy));
        String catalogHash = digest(List.of(SCHEMA_VERSION, sources, capabilities, bindings));
        String contentHash = digest(List.of(buildSha, promptHash, modelHash, policyHash, catalogHash));
        return new RuntimeManifest(SCHEMA_VERSION, instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus,
                promptHash, modelHash, policyHash, catalogHash, contentHash, sources, capabilities, bindings,
                searchProvider, policy, model);
    }
    public RuntimeManifest withPrompt(String prompt) {
        if (schemaVersion != SCHEMA_VERSION) throw new IllegalStateException("Cannot promote a legacy manifest");
        return create(instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus, prompt,
                sources, capabilities, bindings, searchProvider, policy, model);
    }
    public boolean validHashes(String prompt) {
        return schemaVersion == SCHEMA_VERSION && equals(withPrompt(prompt));
    }

    /** Verifies the immutable publication even when the caller has no access to the prompt. */
    public boolean intact() {
        return schemaVersion == SCHEMA_VERSION && sha256(model).equals(modelHash)
                && digest(List.of(searchProvider,policy)).equals(policyHash)
                && digest(List.of(schemaVersion,sources,capabilities,bindings)).equals(catalogHash)
                && digest(List.of(buildSha,promptHash,modelHash,policyHash,catalogHash)).equals(contentHash);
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
