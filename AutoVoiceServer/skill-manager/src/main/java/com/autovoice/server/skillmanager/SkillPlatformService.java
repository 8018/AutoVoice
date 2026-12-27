package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/** Unified Skill Platform V1 service: revisions, candidates, evidence gates, releases and lifecycle. */
public final class SkillPlatformService implements AutoCloseable {
    public static final List<String> BUILTIN_SKILLS = SkillPlatformRules.BUILTIN_SKILLS;

    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformMigrator migrator;
    private final SkillPlatformEvaluation evaluation;
    private final PlatformManifests manifests;
    private final SkillPlatformCatalogService catalog;
    private final SkillConnections sources;
    private final SkillPlatformPreviewService previewService;
    private final ReleaseQueries queries;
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
        this.manifests = new PlatformManifests(store, runtime);
        SkillWebhookNotifier effectiveNotifier = notifier == null ? id -> {} : notifier;
        EvaluationSuiteStore suites = new EvaluationSuiteStore(legacy);
        this.previewService = new SkillPlatformPreviewService(manifests, store, compiler, suites, clock);
        this.evaluation = new SkillPlatformEvaluation(legacy, store, manifests, previewService, evaluations, runtime, clock);
        this.queries = new ReleaseQueries(new ReleaseSnapshots(store),
                runtime == null ? List::of : runtime::instanceIds,
                runtime == null ? () -> null : runtime::status, clock);
        this.releaseCoordinator = new SkillPlatformReleaseCoordinator(
                manifests, legacy, store, compiler, evaluation, runtime, effectiveNotifier, clock, queries);
        this.sources = new SkillConnections(manifests, store, effectiveNotifier);
        this.catalog = new SkillPlatformCatalogService(manifests, releaseCoordinator, legacy, store, sources);
        if (!store.migrated()) migrator.migrate();
        new ConnectionPinWriter(store).upgrade(manifests);
        ensureInitialArtifacts();
        alignInitialBaselineBuild();
    }

    SkillPlatformMigrator migrator() { return migrator; }
    SkillPlatformStore store() { return store; }
    SkillPlatformEvaluation evaluation() { return evaluation; }
    SqliteSkillStore legacy() { return legacy; }

    public MigrationReport migrate() {
        var report = migrator.migrate();
        ensureInitialArtifacts();
        return report;
    }

    MigrationReport migrationReport() { return store.migrationReport(); }

    boolean readOnlyAuthorized() { return manifests.readOnlyAuthorized(); }
    public boolean migrationAllowed() { return manifests.migrationAllowed(); }
    RuntimeManifest parseManifest(String json) { return ManifestCodec.parse(json); }
    RuntimeManifest activeManifest() { return manifests.activeManifest(); }
    RuntimeManifest desiredManifest() { return manifests.desiredManifest(); }
    long activeReleaseSeq() { return manifests.activeReleaseSeq(); }
    RuntimeManifest manifestForHash(String hash) { return manifests.manifestForHash(hash); }
    void storeManifestArtifacts(RuntimeManifest manifest, String businessPrompt, String chatPrompt) { manifests.storeManifestArtifacts(manifest, businessPrompt, chatPrompt); }
    String promptForManifest(RuntimeManifest manifest, String scope) { return manifests.promptForManifest(manifest, scope); }
    String rawPrompt(String scope) { return manifests.rawPrompt(scope); }
    int activePromptRevision(String scope) { return manifests.activePromptRevision(scope); }
    int latestPromptRevision(String scope) { return manifests.latestPromptRevision(scope); }
    void ensureInitialArtifacts() { manifests.ensureInitialArtifacts(); }
    static boolean canRefreshInitialBuild(RuntimeManifest active, RuntimeManifest installed) { return ReleaseBuildEvidence.canRefreshInitialBuild(active, installed); }
    static boolean sameReleaseNewBuild(RuntimeManifest active, RuntimeManifest installed) { return ReleaseBuildEvidence.sameReleaseNewBuild(active, installed); }
    void alignInitialBaselineBuild() { manifests.alignInitialBaselineBuild(); }

    // ---------- catalog / workspace / lifecycle delegation ----------

    public WorkspaceView workspace() { return legacy.transaction(catalog::workspace); }
    public List<SkillSummary> skillsForApi() { return catalog.skillsForApi(); }
    public SkillDetail skillDetail(String id) { return catalog.skillDetail(id); }
    public List<ConnectionView> connections() { return sources.connections(); }
    public List<ToolView> toolViews() { return sources.toolViews(); }
    public List<ToolRevision> toolRevisions(String connectionId, String name) {
        return sources.toolRevisions(connectionId, name);
    }
    public List<Map<String, Object>> connectionImpact(String id) { return sources.connectionImpact(id); }
    public SkillDetail saveSkill(SkillInput input) { return catalog.saveSkill(input); }
    public SkillSummary duplicateSkill(String sourceId, String newId) { return catalog.duplicateSkill(sourceId, newId); }
    public SkillImpact impactFor(String id, String action) { return catalog.impactFor(id, action); }
    public LifecycleResult changeLifecycle(String id, String action, Boolean confirmed, String actor, String sessionId) {
        return catalog.changeLifecycle(id, action, confirmed, actor, sessionId);
    }
    public void deleteRevision(String id, int revision) { catalog.deleteRevision(id, revision); }
    ConnectionView rotateCredential(String id, ConnectionInput input, String actor, String session) {
        return sources.rotateCredential(id, input, actor, session);
    }

    public ConnectionView saveConnection(ConnectionInput input) { return sources.saveConnection(input); }
    public ImportResult importTools(String connectionId, List<ToolInfo> discovered) {
        return sources.importTools(connectionId, discovered);
    }
    public ConnectionView revokeCredential(String connectionId, String actor, String sessionId) {
        return sources.revokeCredential(connectionId, actor, sessionId);
    }
    public PromptState savePrompt(String scope, String value, Integer baseRevision, String actor) {
        return legacy.serializedTransaction(() -> catalog.savePrompt(scope, value, baseRevision, actor));
    }
    public PromptState promptState(String scope) { return legacy.transaction(() -> catalog.promptState(scope)); }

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

    ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        return releaseCoordinator.confirmBuild(seq, expectedBuild, actor, session);
    }

    public ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        return releaseCoordinator.confirmCandidate(candidateHash, request);
    }

    public ReleaseView refreshReceipts(long seq) {
        return releaseCoordinator.refreshReceipts(seq);
    }

    public ReleaseView retryRelease(long seq) { return releaseCoordinator.retryRelease(seq); }

    public ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
        return releaseCoordinator.recoverRelease(failedSeq, request);
    }

    public CandidateView createRollbackCandidate(long targetSeq) {
        return releaseCoordinator.createRollbackCandidate(targetSeq);
    }

    public List<ReleaseView> releases() { return queries.releases(); }
    public ReleaseView release(long seq) { return queries.release(seq); }
    Map<String, Long> revocations() { return store.revocationWatermarks(); }

    public PlatformConfig runtimePlatformConfig() { return queries.runtimePlatformConfig(); }

    // ---------- evaluation delegation ----------

    public TaskView createTask(TaskRequest request) { return evaluation.createTask(request); }
    public TaskView runTaskNow(String taskId) { return evaluation.runTaskNow(taskId); }
    public CompletableFuture<TaskView> runTaskAsync(String taskId) { return evaluation.runTaskAsync(taskId); }
    public TaskView cancelTask(String taskId) { return evaluation.cancelTask(taskId); }
    public TaskView deriveFailedTask(String parentTaskId) { return evaluation.deriveFailedTask(parentTaskId); }
    public Summary taskSummary(String taskId) { return evaluation.summary(taskId); }
    public ChatValidation validateChat(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
        return evaluation.validateChat(candidate);
    }
    public Readiness readiness(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
        return evaluation.readiness(candidate);
    }
    public void recoverTasks() { evaluation.recoverTasks(); }

    @Override public void close() { evaluation.close(); }
}
