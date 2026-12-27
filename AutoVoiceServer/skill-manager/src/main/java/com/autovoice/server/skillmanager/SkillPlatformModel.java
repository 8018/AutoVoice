package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.util.List;

/** JSON-safe platform V1 objects. Secrets never leave the manager in these records except the gateway view. */
final class SkillPlatformModel {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private SkillPlatformModel() {}

    static String canonical(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (IOException error) { throw new IllegalStateException("cannot serialize platform object", error); }
    }

    static String hash(Object value) {
        return RuntimeManifest.sha256(canonical(value));
    }

    record ToolBinding(String sourceId, String toolName, long toolRevision) {
        String key() { return sourceId + "/" + toolName; }
    }

    record SkillRevision(String id, int revision, String range, String name, String description,
                         String instructions, List<ToolBinding> bindings, boolean builtin,
                         List<StudioStore.Example> examples, String scope,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                         List<MigrationIssue> bindingIssues,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         SkillRouter.RoutingSpec routing) {
        SkillRevision(String id, int revision, String range, String name, String description,
                      String instructions, List<ToolBinding> bindings, boolean builtin,
                      List<StudioStore.Example> examples, String scope) {
            this(id, revision, range, name, description, instructions, bindings, builtin, examples, scope, List.of(), null);
        }
        SkillRevision(String id, int revision, String range, String name, String description,
                      String instructions, List<ToolBinding> bindings, boolean builtin,
                      List<StudioStore.Example> examples, String scope, List<MigrationIssue> bindingIssues) {
            this(id, revision, range, name, description, instructions, bindings, builtin, examples, scope, bindingIssues, null);
        }
        SkillRevision {
            bindingIssues = bindingIssues == null ? List.of() : List.copyOf(bindingIssues);
            range = range == null ? "" : range;
            name = name == null ? "" : name;
            description = description == null ? "" : description;
            instructions = instructions == null ? "" : instructions;
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
            examples = examples == null ? List.of() : List.copyOf(examples);
            scope = scope == null || scope.isBlank() ? ("chat".equals(range) ? "chat" : "llm") : scope;
            routing = routing == null || routing.isEmpty() ? null : routing;
        }
        String contentHash() { return hash(new SkillRevision(id, 0, range, name, description, instructions,
                bindings, builtin, examples, scope, bindingIssues, routing)); }
        String effectiveRange() { return range == null ? "" : range.strip().toLowerCase(); }
        SkillRouter.RoutingSpec effectiveRouting() { return routing == null ? SkillRouter.RoutingSpec.EMPTY : routing; }
    }

    record ToolRevision(String connectionId, String name, int revision, String description,
                        JsonNode inputSchema, boolean readOnly, boolean parallelSafe,
                        boolean cacheSuccess, boolean approvedOperation, int connectionRevision,
                        String status) {
        ToolRevision {
            description = description == null ? "" : description;
            status = status == null ? "active" : status;
        }
        String contentHash() {
            return hash(new ToolRevision(connectionId, name, 0, description, inputSchema, readOnly,
                    parallelSafe, cacheSuccess, approvedOperation, connectionRevision, status));
        }
    }

    record ConnectionRevision(String id, int revision, String name, String description, String scope,
                              String mcpUrl, String authHeader, String authValue, String toolsJson,
                              boolean enabled, List<String> capabilities, boolean revoked,
                              String credentialVersion) {
        ConnectionRevision {
            name = name == null ? "" : name;
            description = description == null ? "" : description;
            scope = "chat".equals(scope) ? "chat" : "llm";
            mcpUrl = mcpUrl == null ? "" : mcpUrl;
            authHeader = authHeader == null ? "" : authHeader;
            authValue = authValue == null ? "" : authValue;
            toolsJson = toolsJson == null ? "[]" : toolsJson;
            capabilities = capabilities == null ? null : List.copyOf(capabilities);
            credentialVersion = credentialVersion == null ? "" : credentialVersion;
        }
        String credentialDigest() {
            return "v2:" + new com.autovoice.server.skillmcp.SkillConfig(id, name, description, scope, mcpUrl,
                    authHeader, authValue, toolsJson, enabled, revision, capabilities).fingerprint(Boolean.toString(revoked));
        }
        boolean credentialValid() {
            return credentialDigest().equals(credentialVersion)
                    || RuntimeManifest.sha256(authHeader + "\u0000" + authValue).equals(credentialVersion);
        }
    }

    record PromptCandidate(String scope, int baseRevision, String value, long createdAt, long updatedAt) {}

    record CaseRevision(String caseId, int revision, JsonNode body, boolean archived, long createdAt) {
        String contentHash() { return hash(body); }
    }

    record Candidate(String candidateHash, long baseReleaseSeq, String baseHash,
                     RuntimeManifest manifest, JsonNode changes, JsonNode dependency,
                     String status, List<String> blockers, long createdAt, long updatedAt) {
        Candidate {
            changes = changes == null ? JSON.createObjectNode() : changes;
            dependency = dependency == null ? JSON.createObjectNode() : dependency;
            blockers = blockers == null ? List.of() : List.copyOf(blockers);
        }
    }

    record TargetView(String instanceId, String desiredHash, long desiredSeq, String desiredReleaseId,
                      String state, String observedHash, long observedSeq, String buildSha,
                      String reason, long lastObservedAt, long ackSeq, String ackHash) {}

    record EventView(long seq, Long releaseSeq, String type, String actor, String sessionId,
                     String reason, JsonNode data, long createdAt) {}

    record LiveHealth(String state, List<TargetView> targets, List<String> anomalies, String feedBlocker,
                      String availableBuild, String recoveryBuild) {
        LiveHealth(String state, List<TargetView> targets, List<String> anomalies) {
            this(state, targets, anomalies, "", "", "");
        }
    }

    record ReleaseWatermark(long sequence, long receiptVersion) {}

    record ReleaseView(long seq, String releaseId, Long parentSeq, String baseHash, String candidateHash,
                       String contentHash, String manifestJson, String status, Long rollbackTargetSeq,
                       String reason, String actor, String sessionId, String idempotencyKey,
                       long createdAt, Long confirmedAt, Long activatedAt,
                       List<TargetView> targets, List<EventView> events, LiveHealth liveHealth) {
        ReleaseView observed(LiveHealth health) {
            return new ReleaseView(seq, releaseId, parentSeq, baseHash, candidateHash, contentHash, manifestJson,
                    status, rollbackTargetSeq, reason, actor, sessionId, idempotencyKey, createdAt, confirmedAt,
                    activatedAt, targets, events, health);
        }
    }

    record TaskItemView(int itemId, String caseId, String arm, String mode, int trial,
                        String status, Long reportSeq, String error, String evidenceHash, int attempts) {}

    record TaskView(String taskId, String parentTaskId, String purpose, String candidateHash,
                    String baselineHash, String suiteHash, JsonNode plan, String status,
                    boolean diagnostic, long createdAt, long updatedAt, boolean cancelled,
                    List<TaskItemView> items) {}

    record EvidenceView(String taskId, String caseId, String arm, String mode, int trial,
                        long reportSeq, String candidateHash, String baselineHash, String suiteHash,
                        String dependencyHash, String status, String bodyHash, boolean complete,
                        long createdAt) {}

    record MigrationIssue(String kind, String reference, String detail) {}

    record MigrationReport(long runAt, boolean switchAllowed, List<MigrationIssue> issues,
                           int connections, int tools, int skills, int prompts, String initialManifestHash) {
        MigrationReport {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    record SkillSummary(String id, int revision, String range, String name, String description,
                        String instructions, List<ToolBinding> bindings, boolean builtin,
                        List<StudioStore.Example> examples, String scope, String status,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        SkillRouter.RoutingSpec routing) {
        SkillSummary(String id, int revision, String range, String name, String description,
                     String instructions, List<ToolBinding> bindings, boolean builtin,
                     List<StudioStore.Example> examples, String scope, String status) {
            this(id, revision, range, name, description, instructions, bindings, builtin, examples, scope, status, null);
        }
    }

    record ToolView(String connectionId, String name, int revision, String description,
                    JsonNode inputSchema, boolean readOnly, boolean parallelSafe, boolean cacheSuccess,
                    boolean approvedOperation, int connectionRevision, String status,
                    String contentHash, List<String> referencedBy) {}

    record ConnectionView(String id, int revision, String name, String description, String scope,
                          String mcpUrl, String authHeader, String authValue, String toolsJson,
                          boolean enabled, List<String> capabilities, boolean revoked,
                          String credentialVersion, List<String> referencedBy, List<String> affectedSkills) {}

    record SkillImpact(String skillId, String range, int revision, List<String> tools, boolean blocked, String reason) {}
}
