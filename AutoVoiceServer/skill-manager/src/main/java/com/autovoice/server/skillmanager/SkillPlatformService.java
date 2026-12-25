package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Unified Skill Platform V1 service: revisions, candidates, evidence gates, releases and lifecycle. */
public final class SkillPlatformService implements AutoCloseable {
    public static final List<String> BUILTIN_SKILLS = List.of("core-navigation", "core-safety");
    static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            "mcp_tools_get", "mcp_tools_execute");

    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformMigrator migrator;
    private final SkillPlatformEvaluation evaluation;
    private final RuntimeManifestClient runtime;
    private final SkillPlatformCatalogService catalog;
    private final SkillPlatformPreviewService previewService;
    private final SkillPlatformReleaseCoordinator releaseCoordinator;

    SkillPlatformService(SqliteSkillStore legacy, SkillPlatformStore store, ConfigService config,
                         RuntimeManifestClient runtime, StudioEvaluationClient evaluations,
                         SkillWebhookNotifier notifier) {
        this(legacy, store, config, runtime, evaluations, notifier, System::currentTimeMillis);
    }

    SkillPlatformService(SqliteSkillStore legacy, SkillPlatformStore store, ConfigService config,
                         RuntimeManifestClient runtime, StudioEvaluationClient evaluations,
                         SkillWebhookNotifier notifier, LongSupplier clock) {
        this.legacy = legacy;
        this.store = store;
        // Legacy Studio tables must exist before an idempotent migration inspects them.
        try { new StudioStore(legacy); } catch (Exception e) { throw new IllegalStateException("studio schema", e); }
        this.compiler = new SkillManifestCompiler(store);
        this.migrator = new SkillPlatformMigrator(legacy, store, compiler, clock);
        this.runtime = runtime;
        SkillWebhookNotifier effectiveNotifier = notifier == null ? id -> {} : notifier;
        EvaluationSuiteStore suites = new EvaluationSuiteStore(legacy);
        this.evaluation = new SkillPlatformEvaluation(legacy, store, this, evaluations, runtime, clock);
        this.catalog = new SkillPlatformCatalogService(this, legacy, store, effectiveNotifier);
        this.previewService = new SkillPlatformPreviewService(this, store, compiler, suites, clock);
        this.releaseCoordinator = new SkillPlatformReleaseCoordinator(
                this, legacy, store, compiler, evaluation, runtime, effectiveNotifier, clock);
        if (!store.migrated()) migrator.migrate();
        ensureInitialArtifacts();
        alignInitialBaselineBuild();
    }

    SkillPlatformMigrator migrator() { return migrator; }
    SkillPlatformStore store() { return store; }
    SkillPlatformEvaluation evaluation() { return evaluation; }
    SqliteSkillStore legacy() { return legacy; }

    static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
    static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    static ResponseStatusException precondition(String message) {
        return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, message);
    }

    /** Persist only a non-sensitive session identifier, never a raw cookie or session token. */
    static String safeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "";
        String value = sessionId.strip();
        if (value.matches("sess-[0-9a-f]{16}")) return value;
        if (value.length() > 64) value = RuntimeManifest.sha256(value).substring(0, 32);
        return "sess-" + RuntimeManifest.sha256(value).substring(0, 16);
    }

    boolean readOnlyAuthorized() {
        return Boolean.parseBoolean(System.getProperty("autovoice.evaluation.allowReadonly",
                System.getenv().getOrDefault("AUTOVOICE_EVALUATION_ALLOW_READONLY", "false")));
    }

    public boolean migrationAllowed() {
        var report = store.migrationReport();
        return report == null || report.switchAllowed();
    }

    public MigrationReport migrate() {
        var report = migrator.migrate();
        ensureInitialArtifacts();
        return report;
    }

    MigrationReport migrationReport() { return store.migrationReport(); }

    // ---------- manifest artifacts ----------

    RuntimeManifest parseManifest(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            RuntimeManifest manifest = JSON.readValue(json, RuntimeManifest.class);
            return manifest.intact() ? manifest : null;
        } catch (IOException e) { return null; }
    }

    RuntimeManifest activeManifest() {
        return parseManifest(store.setting("platform_active_manifest", ""));
    }

    RuntimeManifest desiredManifest() {
        var desired = parseManifest(store.setting("platform_desired_manifest", ""));
        return desired != null ? desired : activeManifest();
    }

    long activeReleaseSeq() {
        try { return Long.parseLong(store.setting("platform_active_release_seq", "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    RuntimeManifest manifestForHash(String hash) {
        if (hash == null || hash.isBlank()) return null;
        var manifest = parseManifest(store.setting("platform_manifest_by_hash_" + hash, ""));
        if (manifest != null) return manifest;
        var active = activeManifest();
        if (active != null && active.contentHash().equals(hash)) return active;
        var desired = desiredManifest();
        if (desired != null && desired.contentHash().equals(hash)) return desired;
        for (var release : store.releases()) {
            var parsed = parseManifest(release.manifestJson());
            if (parsed != null && parsed.contentHash().equals(hash)) return parsed;
        }
        return null;
    }

    void storeManifestArtifacts(RuntimeManifest manifest, String businessPrompt, String chatPrompt) {
        if (manifest == null) return;
        store.setSetting("platform_manifest_by_hash_" + manifest.contentHash(), canonical(manifest));
        store.setSetting("platform_prompts_by_manifest_" + manifest.contentHash(), canonical(Map.of(
                "business", businessPrompt == null ? "" : businessPrompt,
                "chat", chatPrompt == null ? "" : chatPrompt)));
    }

    String promptForManifest(RuntimeManifest manifest, String scope) {
        String def = "chat".equals(scope) ? SkillManifestCompiler.CHAT_DEFAULT : SkillManifestCompiler.BUSINESS_DEFAULT;
        if (manifest == null) return def;
        String stored = store.setting("platform_prompts_by_manifest_" + manifest.contentHash(), "");
        if (!stored.isBlank()) {
            try {
                var node = JSON.readTree(stored);
                String value = node.path(scope).asText("");
                if (!value.isBlank()) return value;
            } catch (IOException ignored) {}
        }
        String effective = store.setting("platform_" + scope + "_prompt", "");
        if (!effective.isBlank()) return effective;
        return def;
    }

    String rawPrompt(String scope) {
        String raw = store.setting("platform_" + scope + "_prompt_raw", null);
        if (raw != null) return raw;
        int revision = activePromptRevision(scope);
        if (revision > 0) {
            String value = store.promptValue(scope, revision);
            if (value != null) return value;
        }
        return "";
    }

    int activePromptRevision(String scope) {
        String key = "platform_" + scope + "_active_revision";
        try { return Integer.parseInt(store.setting(key, "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    int latestPromptRevision(String scope) {
        return catalog.latestPromptRevision(scope);
    }

    void ensureInitialArtifacts() {
        var active = activeManifest();
        if (active == null) return;
        if (manifestForHash(active.contentHash()) == null) {
            String business = store.setting("platform_business_prompt",
                    store.setting("platform_business_prompt_raw", ""));
            String chat = store.setting("platform_chat_prompt", store.setting("platform_chat_prompt_raw", ""));
            if (business.isBlank()) business = SkillManifestCompiler.BUSINESS_DEFAULT;
            if (chat.isBlank()) chat = SkillManifestCompiler.CHAT_DEFAULT;
            storeManifestArtifacts(active, business, chat);
        }
        if (store.setting("platform_business_prompt_raw", null) == null) {
            store.setSetting("platform_business_prompt_raw", rawPrompt("business"));
        }
        if (store.setting("platform_chat_prompt_raw", null) == null) {
            store.setSetting("platform_chat_prompt_raw", rawPrompt("chat"));
        }
    }

    /**
     * The initial baseline must carry the build and runtime parameters reported by the verified
     * gateway so that candidate manifests are comparable with instance receipts.
     */
    static boolean canRefreshInitialBuild(RuntimeManifest active, RuntimeManifest installed) {
        return active.releaseSeq() == 0 && installed.releaseSeq() == 0
                && "initial".equals(installed.releaseId()) && "ok".equals(installed.lastRefreshStatus())
                && installed.intact() && !Objects.equals(active.buildSha(), installed.buildSha())
                && Objects.equals(active.promptHash(), installed.promptHash())
                && Objects.equals(active.chatPromptHash(), installed.chatPromptHash())
                && Objects.equals(active.catalogHash(), installed.catalogHash())
                && Objects.equals(active.modelHash(), installed.modelHash())
                && Objects.equals(active.policyHash(), installed.policyHash());
    }

    static boolean sameReleaseNewBuild(RuntimeManifest active, RuntimeManifest installed) {
        return active.intact() && installed.intact() && active.releaseSeq() > 0
                && installed.releaseSeq() == active.releaseSeq() && active.releaseId().equals(installed.releaseId())
                && "ok".equals(installed.lastRefreshStatus()) && !active.buildSha().equals(installed.buildSha())
                && active.promptHash().equals(installed.promptHash())
                && active.chatPromptHash().equals(installed.chatPromptHash())
                && active.modelHash().equals(installed.modelHash())
                && active.policyHash().equals(installed.policyHash())
                && active.catalogHash().equals(installed.catalogHash());
    }

    synchronized void alignInitialBaselineBuild() {
        var active = activeManifest();
        if (active == null || active.releaseSeq() > 0 || runtime == null) return;
        if (store.latestReleaseSeq() != 0) return;
        try {
            var installed = runtime.installation();
            if (installed == null || installed.buildSha() == null || installed.buildSha().isBlank()) return;
            if (active.buildSha() != null && !active.buildSha().isBlank() && active.snapshotVersion() > 0) {
                if (!canRefreshInitialBuild(active, installed)) return;
                // Reuse the attested projection. Never compile newer drafts during a binary upgrade.
                String prompts = store.setting("platform_prompts_by_manifest_" + active.contentHash(), "");
                if (prompts.isBlank()) return;
                store.setSetting("platform_manifest_by_hash_" + installed.contentHash(), canonical(installed));
                store.setSetting("platform_prompts_by_manifest_" + installed.contentHash(), prompts);
                store.setSetting("platform_active_manifest", canonical(installed));
                return;
            }
            ObjectNode changes = JSON.createObjectNode();
            changes.put("initial", true);
            var tools = changes.putArray("tools");
            for (var sources : List.of(active.sources(), active.chatSources())) {
                for (var source : sources) {
                    for (var tool : source.tools()) {
                        tools.addObject().put("connectionId", source.id()).put("name", tool.name());
                    }
                }
            }
            var connections = changes.putArray("connections");
            for (var c : store.connections()) connections.add(c.id());
            changes.putArray("prompts").add("business").add("chat");
            var skills = changes.putArray("skills");
            for (var skill : active.skills()) {
                skills.addObject().put("id", skill.id()).put("revision", skill.revision()).put("action", "update");
            }
            String businessRaw = rawPrompt("business");
            String chatRaw = rawPrompt("chat");
            var compiled = compiler.compile(null, businessRaw, chatRaw, changes, 0, "initial",
                    installed.buildSha(), installed.searchProvider(), installed.policy(),
                    installed.model(), installed.snapshotVersion());
            if (!compiled.blockers().isEmpty()) return;
            var manifest = compiled.manifest();
            store.setSetting("platform_active_manifest", canonical(manifest));
            store.setSetting("platform_active_release_seq", "0");
            store.setSetting("platform_active_release_id", "initial");
            store.setSetting("platform_business_prompt", compiled.businessPrompt());
            store.setSetting("platform_chat_prompt", compiled.chatPrompt());
            store.setSetting("platform_business_prompt_raw", businessRaw);
            store.setSetting("platform_chat_prompt_raw", chatRaw);
            store.setSetting("platform_manifest_by_hash_" + manifest.contentHash(), canonical(manifest));
            store.setSetting("platform_prompts_by_manifest_" + manifest.contentHash(),
                    canonical(Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt())));
            store.setSetting("platform_release_meta_0", canonical(Map.of(
                    "prompts", Map.of("business", compiled.businessPrompt(), "chat", compiled.chatPrompt()),
                    "candidateHash", manifest.contentHash(), "baselineHash", "",
                    "dependencyHash", compiled.dependencyHash())));
        } catch (RuntimeException ignored) { /* unverified gateway keeps local baseline */ }
    }

    // ---------- catalog / workspace / lifecycle delegation ----------

    public WorkspaceView workspace() { return catalog.workspace(); }
    public List<SkillSummary> skillsForApi() { return catalog.skillsForApi(); }
    public SkillDetail skillDetail(String id) { return catalog.skillDetail(id); }
    public List<ConnectionView> connections() { return catalog.connections(); }
    public List<ToolView> toolViews() { return catalog.toolViews(); }
    public List<ToolRevision> toolRevisions(String connectionId, String name) {
        return catalog.toolRevisions(connectionId, name);
    }
    public List<Map<String, Object>> connectionImpact(String id) { return catalog.connectionImpact(id); }
    public SkillDetail saveSkill(SkillInput input) { return catalog.saveSkill(input); }
    public SkillSummary duplicateSkill(String sourceId, String newId) { return catalog.duplicateSkill(sourceId, newId); }
    public SkillImpact impactFor(String id, String action) { return catalog.impactFor(id, action); }
    public LifecycleResult changeLifecycle(String id, String action, Boolean confirmed, String actor, String sessionId) {
        return catalog.changeLifecycle(id, action, confirmed, actor, sessionId);
    }
    public void deleteRevision(String id, int revision) { catalog.deleteRevision(id, revision); }
    public ConnectionView saveConnection(ConnectionInput input) { return catalog.saveConnection(input); }
    public ImportResult importTools(String connectionId, List<ToolInfo> discovered) {
        return catalog.importTools(connectionId, discovered);
    }
    public ConnectionView revokeCredential(String connectionId, String actor, String sessionId) {
        return catalog.revokeCredential(connectionId, actor, sessionId);
    }
    public PromptState savePrompt(String scope, String value, Integer baseRevision, String actor) {
        return catalog.savePrompt(scope, value, baseRevision, actor);
    }
    public PromptState promptState(String scope) { return catalog.promptState(scope); }

    // ---------- cases / preview delegation ----------

    public List<CaseRevision> cases() { return previewService.cases(); }
    public List<CaseRevision> caseHistory(String caseId) { return previewService.caseHistory(caseId); }
    public CaseRevision saveCase(CaseInput input) { return previewService.saveCase(input); }
    public CaseImportResult importCases(List<CaseInput> inputs) { return previewService.importCases(inputs); }
    public CaseRevision archiveCase(String caseId, boolean archived) { return previewService.archiveCase(caseId, archived); }
    SkillManifestCompiler.Compiled compileTrial(SkillRevision skill) { return previewService.compileTrial(skill); }
    public PreviewResult preview(PreviewRequest request) { return previewService.preview(request); }
    public PreviewResult previewChat(PreviewRequest request) { return previewService.previewChat(request); }

    // ---------- candidates / releases / runtime projection delegation ----------

    public CandidateView createCandidate(ChangeRequest request) { return releaseCoordinator.createCandidate(request); }
    public CandidateView candidateView(String candidateHash) { return releaseCoordinator.candidateView(candidateHash); }
    CandidateView candidateView(Candidate candidate) { return releaseCoordinator.candidateView(candidate); }
    public List<CandidateView> candidates() { return releaseCoordinator.candidates(); }
    boolean bookkeepingReleaseAllowed() { return releaseCoordinator.bookkeepingReleaseAllowed(); }
    void projectConnections() { releaseCoordinator.projectConnections(); }

    synchronized ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        return releaseCoordinator.confirmBuild(seq, expectedBuild, actor, session);
    }

    public synchronized ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        return releaseCoordinator.confirmCandidate(candidateHash, request);
    }

    public synchronized ReleaseView refreshReceipts(long seq) {
        return releaseCoordinator.refreshReceipts(seq);
    }

    public ReleaseView retryRelease(long seq) { return releaseCoordinator.retryRelease(seq); }

    public synchronized ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
        return releaseCoordinator.recoverRelease(failedSeq, request);
    }

    public CandidateView createRollbackCandidate(long targetSeq) {
        return releaseCoordinator.createRollbackCandidate(targetSeq);
    }

    public List<ReleaseView> releases() { return releaseCoordinator.releases(); }
    public ReleaseView release(long seq) { return releaseCoordinator.release(seq); }
    public PlatformConfig runtimePlatformConfig() { return releaseCoordinator.runtimePlatformConfig(); }

    // ---------- evaluation delegation ----------

    public TaskView createTask(TaskRequest request) { return evaluation.createTask(request); }
    public TaskView runTaskNow(String taskId) { return evaluation.runTaskNow(taskId); }
    public CompletableFuture<TaskView> runTaskAsync(String taskId) { return evaluation.runTaskAsync(taskId); }
    public TaskView cancelTask(String taskId) { return evaluation.cancelTask(taskId); }
    public TaskView deriveFailedTask(String parentTaskId) { return evaluation.deriveFailedTask(parentTaskId); }
    public Summary taskSummary(String taskId) { return evaluation.summary(taskId); }
    public ChatValidation validateChat(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw notFound("候选不存在");
        return evaluation.validateChat(candidate);
    }
    public Readiness readiness(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw notFound("候选不存在");
        return evaluation.readiness(candidate);
    }
    public void recoverTasks() { evaluation.recoverTasks(); }

    @Override public void close() { evaluation.close(); }
}
