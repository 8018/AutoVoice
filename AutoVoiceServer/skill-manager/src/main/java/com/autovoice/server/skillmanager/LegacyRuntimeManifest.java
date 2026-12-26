package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Read-only v1 boundary. Check the original bytes' canonical projections before translating
 * availability. Keep the original digests for diagnosis, never sign them as a v2 catalog.
 */
record LegacyRuntimeManifest(String instanceId, String buildSha, long snapshotVersion, long publishedAt,
        String lastRefreshStatus, String promptHash, String modelHash, String policyHash, String catalogHash,
        String contentHash, List<Source> sources, List<CapabilityDescriptor> capabilities,
        List<RuntimeManifest.Binding> bindings, String searchProvider, Map<String,Integer> policy, String model) {
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    record Source(String id, long revision, String scope, List<String> declarations,
                  List<FunctionTool> tools, boolean connected, Boolean amapRest) {
        RuntimeManifest.Source project() {
            if (amapRest == null) throw new IllegalArgumentException("Missing v1 availability");
            return new RuntimeManifest.Source(id,revision,scope,declarations,tools,connected,
                    amapRest ? List.of("navigation.route-preview") : List.of());
        }
    }

    private static String digest(List<?> values) throws IOException {
        return RuntimeManifest.sha256(CANONICAL.writeValueAsString(values));
    }

    RuntimeManifest project() throws IOException {
        if (!RuntimeManifest.sha256(model).equals(modelHash)
                || !digest(List.of(searchProvider,policy)).equals(policyHash)
                || !digest(List.of(sources,capabilities,bindings)).equals(catalogHash)
                || !digest(List.of(buildSha,promptHash,modelHash,policyHash,catalogHash)).equals(contentHash)) {
            throw new IOException("Invalid legacy snapshot");
        }
        return new RuntimeManifest(1,instanceId,buildSha,snapshotVersion,publishedAt,lastRefreshStatus,
                promptHash,modelHash,policyHash,catalogHash,contentHash,sources.stream().map(Source::project).toList(),
                capabilities,bindings,searchProvider,policy,model);
    }
}
