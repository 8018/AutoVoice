package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.SkillRouter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** Request/response contracts for the unified Skill Platform V1 admin and runtime APIs. */
public final class SkillPlatformApi {
    private SkillPlatformApi() {}

    public record SkillInput(String id, Integer baseRevision, String range, String name, String description,
                             String instructions, List<ToolBinding> bindings, List<StudioStore.Example> examples,
                             SkillRouter.RoutingSpec routing) {
        public SkillInput(String id, Integer baseRevision, String range, String name, String description,
                          String instructions, List<ToolBinding> bindings, List<StudioStore.Example> examples) {
            this(id, baseRevision, range, name, description, instructions, bindings, examples, null);
        }
    }

    public record ConnectionInput(String id, Integer baseRevision, String name, String description, String scope,
                                  String mcpUrl, String authHeader, String authValue, String toolsJson,
                                  Boolean enabled, List<String> capabilities) {}

    public record ChangeRequest(Long baseReleaseSeq, JsonNode changes) {}

    public record ConfirmRequest(Boolean confirmed, String reason, String idempotencyKey, String actor,
                                 String sessionId, List<String> targetIds) {}

    public record RecoverRequest(Boolean confirmed, String reason, String actor, String sessionId) {}

    public record PreviewRequest(String input, Map<String, Object> context, String candidateHash,
                                 String explicitSkillId) {}

    public record PreviewResult(String route, String reason, String range, String skillId, String skillRevision,
                                String prompt, List<Map<String, Object>> tools, List<String> allowedTools,
                                String requestHash, String requestPreview, List<String> blockers) {}

    public record Readiness(boolean ready, List<String> blockers, String taskId, String summary,
                            String evaluatorTaskStatus, List<EvidenceView> evidence) {}

    public record CandidateView(Candidate candidate, String dependencyHash, Readiness readiness,
                                Map<String, Object> routeSummary) {}

    public record WorkspaceView(String snapshot, Map<String, Object> migration, Long activeReleaseSeq,
                                String activeReleaseId, String activeContentHash, String desiredReleaseId,
                                Long desiredReleaseSeq, String desiredContentHash, String latestReleaseStatus,
                                List<Map<String, Object>> skills, List<ConnectionView> connections,
                                List<ToolView> tools, Map<String, Object> prompts, List<CandidateView> candidates,
                                List<Map<String, Object>> releases, List<TaskView> tasks,
                                List<String> supportedRanges, String workspaceMode) {}

    public record SkillDetail(SkillSummary summary, List<SkillRevision> revisions, SkillRevision activeRevision,
                              List<SkillImpact> impacts, Map<String, Object> tests, Map<String, Object> lastRun) {}

    public record LifecycleResult(String id, String action, String status, SkillImpact impact, Long releaseSeq, String candidateHash) {}

    public record ImportResult(String connectionId, int revision, int imported, int added,
                               List<Map<String, Object>> tools, List<String> affectedSkills, String candidateHint) {}

    public record PromptState(String scope, Integer activeRevision, String activeValue,
                              String activeEffectiveValue, String activeHash, Integer latestRevision,
                              PromptCandidate candidate, List<Map<String, Object>> revisions) {}

    public record CaseInput(String caseId, Integer baseRevision, JsonNode body) {}

    public record CaseImportResult(int imported, List<String> caseIds, List<Map<String, Object>> errors) {}

    public record TaskRequest(String candidateHash, String suiteHash, String purpose, List<String> modes,
                              Integer modelTrials, Boolean diagnostic, String parentTaskId,
                              String explicitSkillId, Budget budget) {}

    public record Budget(Integer maxModelTrials, Double maxCost) {}

    public record Summary(Map<String, Object> groups, Map<String, Object> target, Map<String, Object> regression,
                          List<Map<String, Object>> rows, boolean gainProven, String verdict) {}

    public record ChatValidation(String candidateHash, boolean passed, String evidenceHash,
                                 Map<String, Object> checks, List<String> blockers) {}
}
