package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Unified Skill Platform V1 service: revisions, candidates, evidence gates, releases and lifecycle. */
public final class SkillPlatformService implements AutoCloseable {
    public static final List<String> BUILTIN_SKILLS = List.of("core-navigation", "core-safety");
    static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            "mcp_tools_get", "mcp_tools_execute");
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformMigrator migrator;
    private final SkillPlatformEvaluation evaluation;
    private final ConfigService config;
    private final RuntimeManifestClient runtime;
    private final StudioEvaluationClient evaluations;
    private final SkillWebhookNotifier notifier;
    private final EvaluationSuiteStore suites;
    private final java.util.function.LongSupplier clock;

    SkillPlatformService(SqliteSkillStore legacy, SkillPlatformStore store, ConfigService config,
                         RuntimeManifestClient runtime, StudioEvaluationClient evaluations,
                         SkillWebhookNotifier notifier) {
        this(legacy, store, config, runtime, evaluations, notifier, System::currentTimeMillis);
    }

    SkillPlatformService(SqliteSkillStore legacy, SkillPlatformStore store, ConfigService config,
                         RuntimeManifestClient runtime, StudioEvaluationClient evaluations,
                         SkillWebhookNotifier notifier, java.util.function.LongSupplier clock) {
        this.legacy = legacy;
        this.store = store;
        this.clock = clock;
        // Legacy Studio tables must exist before an idempotent migration inspects them.
        try { new StudioStore(legacy); } catch (Exception e) { throw new IllegalStateException("studio schema", e); }
        this.compiler = new SkillManifestCompiler(store);
        this.migrator = new SkillPlatformMigrator(legacy, store, compiler, clock);
        this.config = config;
        this.runtime = runtime;
        this.evaluations = evaluations;
        this.notifier = notifier == null ? id -> {} : notifier;
        this.suites = new EvaluationSuiteStore(legacy);
        this.evaluation = new SkillPlatformEvaluation(legacy, store, this, evaluations, runtime, clock);
        if (!store.migrated()) migrator.migrate();
        ensureInitialArtifacts();
        alignInitialBaselineBuild();
    }

    SkillPlatformMigrator migrator() { return migrator; }
    SkillPlatformStore store() { return store; }
    SkillPlatformEvaluation evaluation() { return evaluation; }
    SqliteSkillStore legacy() { return legacy; }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static ResponseStatusException precondition(String message) {
        return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, message);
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

    private synchronized void alignInitialBaselineBuild() {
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
            for (var sources : List.of(active.sources(), active.chatSources()))
                for (var source : sources) for (var tool : source.tools())
                    tools.addObject().put("connectionId", source.id()).put("name", tool.name());
            var connections = changes.putArray("connections");
            for (var c : store.connections()) connections.add(c.id());
            changes.putArray("prompts").add("business").add("chat");
            var skills = changes.putArray("skills");
            for (var skill : active.skills()) skills.addObject().put("id", skill.id())
                    .put("revision", skill.revision()).put("action", "update");
            String businessRaw = rawPrompt("business");
            String chatRaw = rawPrompt("chat");
            var compiled = compiler.compile(null, businessRaw, chatRaw, changes, 0, "initial",
                    installed.buildSha(), installed.searchProvider(), installed.policy(), installed.model(), installed.snapshotVersion());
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

    // ---------- workspace / read views ----------

    public WorkspaceView workspace() {
        // The manager may start before the first gateway publishes its build.
        if (activeReleaseSeq() == 0 && store.latestReleaseSeq() == 0) alignInitialBaselineBuild();
        var migration = store.migrationReport();
        var migrationMap = new LinkedHashMap<String, Object>();
        if (migration != null) {
            migrationMap.put("switchAllowed", migration.switchAllowed());
            migrationMap.put("runAt", migration.runAt());
            migrationMap.put("issues", migration.issues());
            migrationMap.put("connections", migration.connections());
            migrationMap.put("tools", migration.tools());
            migrationMap.put("skills", migration.skills());
            migrationMap.put("prompts", migration.prompts());
            migrationMap.put("initialManifestHash", migration.initialManifestHash());
        } else migrationMap.put("switchAllowed", false);
        var active = activeManifest();
        var desired = desiredManifest();
        var releases = store.releases();
        var latestRelease = releases.isEmpty() ? null : releases.getFirst();
        var skills = new ArrayList<Map<String, Object>>();
        for (var builtin : builtinSkills()) skills.add(builtin);
        var activeSkills = active == null ? Map.<String, RuntimeManifest.Skill>of() : active.skills().stream()
                .collect(java.util.stream.Collectors.toMap(RuntimeManifest.Skill::id, s -> s, (a, b) -> a));
        var statuses = store.skillStatuses();
        for (var latest : store.latestSkills()) {
            var activeSkill = activeSkills.get(latest.id());
            String status = statuses.getOrDefault(latest.id(), "draft");
            if ("deleted".equals(status) || "disabled".equals(status)) { /* keep status */ }
            else if (activeSkill != null && activeSkill.revision() == latest.revision()) status = "active";
            else if (activeSkill != null) status = "active_draft";
            var node = new LinkedHashMap<String, Object>();
            node.put("id", latest.id());
            node.put("revision", latest.revision());
            node.put("activeRevision", activeSkill == null ? null : activeSkill.revision());
            node.put("range", latest.range());
            node.put("name", latest.name());
            node.put("description", latest.description());
            node.put("scope", latest.scope());
            node.put("builtin", latest.builtin());
            node.put("status", status);
            node.put("bindingCount", latest.bindings().size());
            node.put("exampleCount", latest.examples().size());
            node.put("bindings", latest.bindings());
            if (latest.routing() != null) node.put("routing", latest.routing());
            skills.add(node);
        }
        var promptStates = new LinkedHashMap<String, Object>();
        promptStates.put("business", promptState("business"));
        promptStates.put("chat", promptState("chat"));
        var candidateViews = new ArrayList<CandidateView>();
        for (var c : store.candidates()) candidateViews.add(candidateView(c));
        var releaseSummaries = new ArrayList<Map<String, Object>>();
        for (var r : releases) {
            var node = new LinkedHashMap<String, Object>();
            node.put("seq", r.seq()); node.put("releaseId", r.releaseId()); node.put("parentSeq", r.parentSeq());
            node.put("baseHash", r.baseHash()); node.put("candidateHash", r.candidateHash());
            node.put("contentHash", r.contentHash()); node.put("status", r.status());
            node.put("rollbackTargetSeq", r.rollbackTargetSeq()); node.put("reason", r.reason());
            node.put("actor", r.actor()); node.put("createdAt", r.createdAt());
            node.put("confirmedAt", r.confirmedAt()); node.put("activatedAt", r.activatedAt());
            node.put("targets", r.targets()); node.put("eventCount", r.events().size());
            releaseSummaries.add(node);
        }
        var connections = new ArrayList<ConnectionView>();
        for (var connection : store.connections()) connections.add(connectionView(connection));
        var tools = toolViews();
        var supportedRanges = new LinkedHashSet<>(SkillRouter.SUPPORTED_RANGES);
        for (var latest : store.latestSkills()) {
            String normalized = SkillRouter.normalizeRange(latest.range());
            if (!normalized.isEmpty()) supportedRanges.add(normalized);
        }
        return new WorkspaceView(workspaceSnapshot(), migrationMap, activeReleaseSeq(),
                store.setting("platform_active_release_id", "initial"),
                active == null ? "" : active.contentHash(),
                desired == null ? "" : desired.releaseId(), desired == null ? 0 : desired.releaseSeq(),
                desired == null ? "" : desired.contentHash(),
                latestRelease == null ? "none" : latestRelease.status(),
                skills, connections, tools, promptStates, candidateViews, releaseSummaries,
                store.tasks(), List.copyOf(supportedRanges), "single-admin");
    }

    private List<Map<String, Object>> builtinSkills() {
        var list = new ArrayList<Map<String, Object>>();
        for (String id : BUILTIN_SKILLS) {
            var node = new LinkedHashMap<String, Object>();
            node.put("id", id);
            node.put("revision", 1);
            node.put("activeRevision", 1);
            node.put("range", "system");
            node.put("name", switch (id) {
                case "core-navigation" -> "导航解析（代码）";
                default -> "内容安全策略（代码）";
            });
            node.put("description", "代码内置能力，只读展示，不通过技能配置覆盖");
            node.put("scope", "llm");
            node.put("builtin", true);
            node.put("status", "readonly");
            node.put("bindingCount", 0);
            node.put("exampleCount", 0);
            node.put("bindings", List.of());
            list.add(node);
        }
        return list;
    }

    private String workspaceSnapshot() {
        var state = new LinkedHashMap<String, Object>();
        var skills = new ArrayList<Object>();
        for (var skill : store.latestSkills()) skills.add(Map.of("id", skill.id(), "revision", skill.revision(),
                "hash", skill.contentHash()));
        state.put("skills", skills);
        var connections = new ArrayList<Object>();
        for (var connection : store.connections()) connections.add(Map.of("id", connection.id(),
                "revision", connection.revision(), "digest", connection.credentialVersion()));
        state.put("connections", connections);
        var tools = new ArrayList<Object>();
        for (var tool : store.latestTools()) tools.add(Map.of("connection", tool.connectionId(), "name", tool.name(),
                "revision", tool.revision(), "hash", tool.contentHash()));
        state.put("tools", tools);
        for (String scope : List.of("business", "chat")) {
            var candidate = store.promptCandidate(scope);
            state.put("prompt_" + scope, candidate == null ? "" : candidate.baseRevision() + ":" + candidate.value());
        }
        return RuntimeManifest.sha256(canonical(state));
    }

    public List<SkillSummary> skillsForApi() {
        var active = activeManifest();
        var activeSkills = active == null ? Map.<String, RuntimeManifest.Skill>of() : active.skills().stream()
                .collect(java.util.stream.Collectors.toMap(RuntimeManifest.Skill::id, s -> s, (a, b) -> a));
        var statuses = store.skillStatuses();
        var list = new ArrayList<SkillSummary>();
        for (var latest : store.latestSkills()) {
            var activeSkill = activeSkills.get(latest.id());
            String status = statuses.getOrDefault(latest.id(), "draft");
            if (activeSkill != null && activeSkill.revision() == latest.revision()) status = "active";
            else if (activeSkill != null && !Set.of("disabled", "deleted").contains(status)) status = "active_draft";
            list.add(new SkillSummary(latest.id(), latest.revision(), latest.range(), latest.name(),
                    latest.description(), latest.instructions(), latest.bindings(), latest.builtin(),
                    latest.examples(), latest.scope(), status, latest.routing()));
        }
        return List.copyOf(list);
    }

    public SkillDetail skillDetail(String id) {
        if (BUILTIN_SKILLS.contains(id)) {
            var summary = new SkillSummary(id, 1, "system", id, "代码内置能力", "", List.of(), true, List.of(), "llm", "readonly");
            return new SkillDetail(summary, List.of(), null, List.of(), Map.of(), Map.of());
        }
        var latest = store.latestSkill(id);
        if (latest == null) throw notFound("技能不存在");
        var active = activeManifest();
        RuntimeManifest.Skill activeSkill = active == null ? null : active.skills().stream()
                .filter(s -> s.id().equals(id)).findFirst().orElse(null);
        SkillRevision activeRevision = null;
        for (var route : active == null ? List.<RuntimeManifest.SkillRoute>of() : active.routes()) {
            if (route.skillId().equals(id)) {
                var revision = store.skill(id, (int) route.skillRevision());
                if (revision != null) activeRevision = revision;
                if (activeSkill == null) activeSkill = active.skills().stream().filter(s -> s.id().equals(id))
                        .findFirst().orElse(null);
            }
        }
        if (activeRevision == null && activeSkill != null) activeRevision = store.skill(id, (int) activeSkill.revision());
        var status = store.skillStatus(id);
        if (activeSkill != null && activeSkill.revision() == latest.revision()) status = "active";
        else if (activeSkill != null && !Set.of("disabled", "deleted").contains(status)) status = "active_draft";
        var summary = new SkillSummary(latest.id(), latest.revision(), latest.range(), latest.name(),
                latest.description(), latest.instructions(), latest.bindings(), latest.builtin(),
                latest.examples(), latest.scope(), status);
        var impacts = new ArrayList<SkillImpact>();
        for (String action : List.of("disable", "restore", "delete")) impacts.add(impactFor(id, action));
        var tests = new LinkedHashMap<String, Object>();
        int singleTasks = 0, regressionTasks = 0;
        String lastStatus = "未评测";
        for (var task : store.tasks()) {
            boolean relevant = task.plan().path("skillId").asText("").equals(id)
                    || task.plan().path("items").toString().contains("\"caseId\"");
            if (relevant && "single".equals(task.purpose())) singleTasks++;
            else if ("regression".equals(task.purpose())) regressionTasks++;
        }
        tests.put("singleTasks", singleTasks);
        tests.put("regressionTasks", regressionTasks);
        tests.put("lastStatus", lastStatus);
        var lastRun = new LinkedHashMap<String, Object>();
        for (var candidate : store.candidates()) {
            if (candidate.changes().toString().contains("\"" + id + "\"")) {
                lastRun.put("candidateHash", candidate.candidateHash());
                lastRun.put("status", candidateView(candidate).readiness().ready() ? "ready_to_confirm" : "pending_test");
                lastRun.put("createdAt", candidate.createdAt());
                break;
            }
        }
        return new SkillDetail(summary, store.skillRevisions(id), activeRevision, impacts, tests, lastRun);
    }

    private ConnectionView connectionView(ConnectionRevision connection) {
        var referencedBy = new ArrayList<String>();
        var affected = new ArrayList<String>();
        for (var skill : store.latestSkills()) {
            boolean uses = skill.bindings().stream().anyMatch(b -> b.sourceId().equals(connection.id()));
            if (uses) {
                referencedBy.add(skill.id());
                if (!skill.effectiveRange().equals(connection.scope()) && !"chat".equals(skill.effectiveRange()))
                    affected.add(skill.id());
            }
        }
        return new ConnectionView(connection.id(), connection.revision(), connection.name(), connection.description(),
                connection.scope(), connection.mcpUrl(), connection.authHeader(),
                connection.authValue().isBlank() ? "" : "****", connection.toolsJson(), connection.enabled(),
                connection.capabilities(), connection.revoked(), connection.credentialVersion(),
                List.copyOf(referencedBy), List.copyOf(affected));
    }

    public List<ConnectionView> connections() {
        var list = new ArrayList<ConnectionView>();
        for (var c : store.connections()) list.add(connectionView(c));
        list.add(builtinVehicleConnectionView());
        return list;
    }

    private ConnectionView builtinVehicleConnectionView() {
        var refs = store.latestSkills().stream()
                .filter(s -> s.bindings().stream().anyMatch(b -> DeviceActionCatalog.isVehicleSource(b.sourceId())))
                .map(SkillRevision::id).toList();
        return new ConnectionView(DeviceActionCatalog.VEHICLE_SOURCE_ID, 1, "内置车控动作",
                "车端终局动作工具（由代码校验参数并下发端侧执行，不经外部 MCP）", "llm",
                "builtin://vehicle", "", "", "[]", true, List.of(), false, "builtin", refs, List.of());
    }

    public List<ToolView> toolViews() {
        var latestSkills = store.latestSkills();
        var list = new ArrayList<ToolView>();
        for (var tool : store.latestTools()) {
            var refs = latestSkills.stream().filter(s -> s.bindings().stream()
                    .anyMatch(b -> b.sourceId().equals(tool.connectionId()) && b.toolName().equals(tool.name())))
                    .map(SkillRevision::id).toList();
            list.add(new ToolView(tool.connectionId(), tool.name(), tool.revision(), tool.description(),
                    tool.inputSchema(), tool.readOnly(), tool.parallelSafe(), tool.cacheSuccess(),
                    tool.approvedOperation(), tool.connectionRevision(), tool.status(), tool.contentHash(), refs));
        }
        for (var fn : DeviceActionCatalog.vehicleTools()) {
            var tool = SkillManifestCompiler.toDeviceActionToolRevision(fn);
            var refs = latestSkills.stream().filter(s -> s.bindings().stream()
                    .anyMatch(b -> b.sourceId().equals(tool.connectionId()) && b.toolName().equals(tool.name())))
                    .map(SkillRevision::id).toList();
            list.add(new ToolView(tool.connectionId(), tool.name(), tool.revision(), tool.description(),
                    tool.inputSchema(), tool.readOnly(), tool.parallelSafe(), tool.cacheSuccess(),
                    tool.approvedOperation(), tool.connectionRevision(), tool.status(), tool.contentHash(), refs));
        }
        return List.copyOf(list);
    }

    public List<ToolRevision> toolRevisions(String connectionId, String name) {
        if (DeviceActionCatalog.isVehicleSource(connectionId)) {
            return DeviceActionCatalog.find(connectionId, name)
                    .map(fn -> List.of(SkillManifestCompiler.toDeviceActionToolRevision(fn)))
                    .orElse(List.of());
        }
        return store.allToolRevisions(connectionId, name);
    }

    public List<Map<String, Object>> connectionImpact(String id) {
        var connection = store.connection(id);
        if (connection == null) throw notFound("连接不存在");
        var list = new ArrayList<Map<String, Object>>();
        for (var skill : store.latestSkills()) {
            var tools = skill.bindings().stream().filter(b -> b.sourceId().equals(id)).map(ToolBinding::toolName).toList();
            if (!tools.isEmpty()) {
                var impact = new LinkedHashMap<String, Object>();
                impact.put("skillId", skill.id());
                impact.put("range", skill.effectiveRange());
                impact.put("revision", skill.revision());
                impact.put("tools", tools);
                impact.put("active", activeManifest() != null && activeManifest().routes().stream()
                        .anyMatch(r -> r.skillId().equals(skill.id())));
                impact.put("action", "先建立候选");
                list.add(impact);
            }
        }
        return list;
    }

    // ---------- skill revisions / lifecycle ----------

    public SkillDetail saveSkill(SkillInput input) {
        if (input == null || input.id() == null) throw bad("缺少技能 ID");
        String id = input.id();
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:")) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        if (!ID.matcher(id).matches()) throw bad("技能 ID 无效");
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停写入与切换");
        var latest = store.latestSkill(id);
        int expected = latest == null ? 0 : latest.revision();
        if (input.baseRevision() != null && input.baseRevision() != expected) throw conflict("草稿版本已变化，请重读工作区");
        if (latest != null && input.baseRevision() == null) throw conflict("缺少基础版本");
        if (input.name() == null || input.name().isBlank() || input.instructions() == null || input.instructions().isBlank())
            throw bad("技能名称和指令不能为空");
        String range = input.range() == null ? "" : input.range().strip().toLowerCase();
        if (range.length() > 32) throw bad("范围过长");
        var bindings = new ArrayList<ToolBinding>();
        var seen = new HashSet<String>();
        for (var binding : input.bindings() == null ? List.<ToolBinding>of() : input.bindings()) {
            if (binding == null || binding.sourceId() == null || binding.toolName() == null
                    || binding.sourceId().isBlank() || binding.toolName().isBlank()) throw bad("工具绑定无效");
            if (RESERVED_TOOL_NAMES.contains(binding.toolName())
                    && !(DeviceActionCatalog.isVehicleSource(binding.sourceId())
                        && DeviceActionCatalog.find(binding.sourceId(), binding.toolName()).isPresent())) {
                throw bad("保留工具不可绑定");
            }
            if (latest != null && !latest.bindingIssues().isEmpty() && binding.toolRevision() <= 0)
                throw bad("请明确选择工具修订以重新绑定");
            ToolRevision tool;
            if (DeviceActionCatalog.isVehicleSource(binding.sourceId())) {
                tool = (binding.toolRevision() <= 0 || binding.toolRevision() == 1)
                        ? DeviceActionCatalog.find(binding.sourceId(), binding.toolName())
                                .map(SkillManifestCompiler::toDeviceActionToolRevision).orElse(null)
                        : null;
            } else {
                tool = binding.toolRevision() > 0
                        ? store.tool(binding.sourceId(), binding.toolName(), (int) binding.toolRevision()) : null;
                if (tool == null && binding.toolRevision() <= 0) {
                    tool = store.toolsForConnection(binding.sourceId()).stream()
                            .filter(t -> t.name().equals(binding.toolName())).findFirst().orElse(null);
                }
            }
            if (tool == null) throw bad("工具不存在或修订无效 " + binding.sourceId() + "/" + binding.toolName());
            if (!seen.add(binding.sourceId() + "/" + binding.toolName())) throw bad("重复绑定工具 " + binding.toolName());
            bindings.add(new ToolBinding(binding.sourceId(), binding.toolName(), tool.revision()));
        }
        var examples = input.examples() == null ? List.<StudioStore.Example>of() : input.examples();
        validateExamples(examples);
        var body = new SkillRevision(id, expected + 1, range, input.name().trim(),
                input.description() == null ? "" : input.description(), input.instructions(), bindings,
                false, examples, "chat".equals(range) ? "chat" : "llm", List.of(),
                "chat".equals(range) ? null : input.routing());
        if (canonical(body).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 512_000)
            throw bad("技能内容过大");
        var saved = store.appendSkillRevision(body);
        if (store.skillStatus(id) == null) store.setSkillStatus(id, "draft");
        return skillDetail(id);
    }

    private static void validateExamples(List<StudioStore.Example> examples) {
        for (var e : examples) {
            if (e == null || e.input() == null || e.input().isBlank() || e.fixtures() == null || e.expected() == null
                    || e.requiredTool() == null || e.forbiddenTool() == null
                    || (!e.requiredTool().isBlank() && e.requiredTool().equals(e.forbiddenTool())))
                throw bad("示例格式无效");
            for (var f : e.fixtures()) {
                if (f == null || f.name() == null || f.name().isBlank() || f.arguments() == null
                        || !f.arguments().isObject() || f.result() == null) throw bad("示例固定数据无效");
            }
        }
    }

    public SkillSummary duplicateSkill(String sourceId, String newId) {
        if (sourceId == null || BUILTIN_SKILLS.contains(sourceId) || sourceId.startsWith("builtin:"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        if (newId == null || !ID.matcher(newId).matches()) throw bad("新技能 ID 无效");
        if (BUILTIN_SKILLS.contains(newId) || newId.startsWith("builtin:"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        if (store.latestSkill(newId) != null) throw conflict("技能 ID 已存在");
        var source = store.latestSkill(sourceId);
        if (source == null) throw notFound("技能不存在");
        if (!source.bindingIssues().isEmpty()) throw conflict("请先重新绑定失效工具");
        var copy = new SkillRevision(newId, 1, source.range(), source.name(), source.description(),
                source.instructions(), source.bindings(), false, source.examples(), source.scope(),
                List.of(), source.routing());
        store.appendSkillRevision(copy);
        store.setSkillStatus(newId, "draft");
        return skillsForApi().stream().filter(s -> s.id().equals(newId)).findFirst().orElseThrow();
    }

    public SkillImpact impactFor(String id, String action) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:"))
            return new SkillImpact(id, "system", 1, List.of(), true, "builtin_readonly");
        var latest = store.latestSkill(id);
        if (latest == null) throw notFound("技能不存在");
        var active = activeManifest();
        boolean activeRoute = active != null && active.routes().stream().anyMatch(r -> r.skillId().equals(id));
        boolean published = store.releases().stream().anyMatch(r -> r.manifestJson().contains("\"id\":\"" + id + "\""));
        boolean referencedByTask = store.tasks().stream().anyMatch(t -> t.plan().path("skillId").asText("").equals(id)
                || t.plan().toString().contains("\"id\":\"" + id + "\""));
        var tools = latest.bindings().stream().map(ToolBinding::toolName).toList();
        String range = latest.effectiveRange();
        boolean blocked = false;
        String reason = "";
        if ("restore".equals(action)) {
            if (!latest.bindingIssues().isEmpty()) {
                blocked = true; reason = latest.bindingIssues().getFirst().kind();
            } else if (!SkillRouter.isSupportedRange(range) && !"chat".equals(range)) {
                blocked = true; reason = "unsupported_range";
            } else if (active != null && active.routes().stream().anyMatch(r -> r.range().equals(range)
                    && !r.skillId().equals(id))) {
                blocked = true; reason = "range_occupied";
            } else {
                for (var b : latest.bindings()) {
                    if (DeviceActionCatalog.isVehicleSource(b.sourceId())) {
                        if (b.toolRevision() != 1 || DeviceActionCatalog.find(b.sourceId(), b.toolName()).isEmpty()) {
                            blocked = true; reason = "tool_unavailable:" + b.key(); break;
                        }
                        continue;
                    }
                    var tool = store.tool(b.sourceId(), b.toolName(), (int) b.toolRevision());
                    var connection = store.connection(b.sourceId());
                    if (tool == null || !tool.readOnly() || !"active".equals(tool.status())) {
                        blocked = true; reason = "tool_unavailable:" + b.key(); break;
                    }
                    if (connection == null || connection.revoked() || !connection.enabled() || connection.mcpUrl().isBlank()) {
                        blocked = true; reason = "endpoint_or_credential_unavailable:" + b.sourceId(); break;
                    }
                }
            }
        } else if ("delete".equals(action)) {
            if (published && !activeRoute) {
                // Soft delete keeps history readable; physical revision deletion is rejected separately.
            }
        }
        return new SkillImpact(id, range, latest.revision(), tools, blocked, reason);
    }

    public LifecycleResult changeLifecycle(String id, String action, Boolean confirmed, String actor, String sessionId) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        String normalized = action == null ? "" : action.strip().toLowerCase();
        if (!Set.of("disable", "restore", "delete").contains(normalized)) throw bad("未知生命周期操作");
        if (store.latestSkill(id) == null) throw notFound("技能不存在");
        var impact = impactFor(id, normalized);
        if (impact.blocked()) throw conflict("不能" + normalized + "：" + impact.reason());
        if (!Boolean.TRUE.equals(confirmed))
            return new LifecycleResult(id, normalized, "confirmation_required", impact, null, null);
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停切换");
        if (!bookkeepingReleaseAllowed()) throw conflict("存在未完成或部分生效发布，请先处理");
        var active = activeManifest();
        if (active == null) throw conflict("缺少当前生效清单");
        ObjectNode changes = JSON.createObjectNode();
        changes.putArray("skills").addObject().put("id", id).put("action", normalized);
        var candidate = createCandidate(new ChangeRequest(activeReleaseSeq(), changes)).candidate();
        if (!candidate.blockers().isEmpty())
            throw conflict("生命周期影响检查未通过：" + String.join("; ", candidate.blockers()));
        return new LifecycleResult(id, normalized, "pending_test", impact, null, candidate.candidateHash());
    }

    public void deleteRevision(String id, int revision) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        var target = store.skill(id, revision);
        if (target == null) throw notFound("技能修订不存在");
        boolean referenced = false;
        for (var release : store.releases()) {
            if (release.manifestJson().contains("\"id\":\"" + id + "\"") &&
                    (release.manifestJson().contains("\"revision\":" + revision + ",") ||
                     release.manifestJson().contains("\"revision\":" + revision + "}")))
                referenced = true;
        }
        var active = activeManifest();
        if (active != null && active.skills().stream().anyMatch(s -> s.id().equals(id) && s.revision() == revision))
            referenced = true;
        if (store.tasks().stream().anyMatch(t -> t.plan().path("skillId").asText("").equals(id)))
            referenced = true;
        var taskCandidates = new HashSet<String>();
        for (var task : store.tasks()) if (task.candidateHash() != null) taskCandidates.add(task.candidateHash());
        for (var candidate : store.candidates()) {
            if (!taskCandidates.contains(candidate.candidateHash())) continue;
            if (candidate.manifest().skills().stream().anyMatch(s -> s.id().equals(id) && s.revision() == revision))
                referenced = true;
        }
        if (referenced) throw conflict("该修订被发布、任务或回滚引用，不能物理删除");
        try (var c = legacy.connect(); var q = c.prepareStatement(
                "DELETE FROM platform_skills WHERE id=? AND revision=?")) {
            q.setString(1, id); q.setInt(2, revision);
            if (q.executeUpdate() != 1) throw notFound("技能修订不存在");
        } catch (SQLException e) { throw new IllegalStateException("revision delete failed", e); }
    }

    // ---------- connections / tools ----------

    public ConnectionView saveConnection(ConnectionInput input) {
        if (input == null || input.id() == null || !ID.matcher(input.id()).matches()) throw bad("连接 ID 无效");
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停写入与切换");
        var existing = store.connection(input.id());
        int expected = existing == null ? 0 : existing.revision();
        if (input.baseRevision() != null && input.baseRevision() != expected) throw conflict("连接版本已变化，请重读工作区");
        if (existing != null && input.baseRevision() == null) throw conflict("缺少基础版本");
        String scope;
        if (input.scope() == null || input.scope().isBlank()) scope = existing == null ? "llm" : existing.scope();
        else if ("llm".equals(input.scope()) || "chat".equals(input.scope())) scope = input.scope();
        else scope = null;
        if (scope == null) throw bad("不支持的模型域");
        String authValue = input.authValue() == null || input.authValue().isBlank()
                ? (existing == null ? "" : existing.authValue()) : input.authValue();
        String toolsJson = input.toolsJson() == null ? (existing == null ? "[]" : existing.toolsJson()) : input.toolsJson();
        try {
            var parsed = JSON.readTree(toolsJson);
            if (!parsed.isArray()) throw bad("工具清单格式无效");
        } catch (IOException e) { throw bad("工具清单格式无效"); }
        var body = new ConnectionRevision(input.id(), expected + 1,
                input.name() == null ? (existing == null ? "" : existing.name()) : input.name(),
                input.description() == null ? (existing == null ? "" : existing.description()) : input.description(),
                scope,
                input.mcpUrl() == null ? (existing == null ? "" : existing.mcpUrl()) : input.mcpUrl(),
                input.authHeader() == null ? (existing == null ? "" : existing.authHeader()) : input.authHeader(),
                authValue, toolsJson,
                input.enabled() == null ? (existing == null || existing.enabled()) : input.enabled(),
                input.capabilities() == null ? (existing == null ? null : existing.capabilities()) : input.capabilities(),
                existing != null && existing.revoked(), "");
        if (existing != null && existing.revoked()) throw conflict("已撤销凭据的连接不能通过编辑恢复");
        store.appendConnectionRevision(body);
        return connectionView(store.connection(input.id()));
    }

    public ImportResult importTools(String connectionId, List<ToolInfo> discovered) {
        var connection = store.connection(connectionId);
        if (connection == null) throw notFound("连接不存在");
        if (discovered == null || discovered.isEmpty()) throw bad("未发现可用工具");
        Map<String, JsonNode> selection = new HashMap<>();
        try {
            var arr = JSON.readTree(connection.toolsJson());
            if (arr.isArray()) for (var item : arr)
                if (item.path("name").isTextual()) selection.put(item.path("name").asText(), item);
        } catch (IOException ignored) {}
        boolean explicit = !selection.isEmpty();
        var resultTools = new ArrayList<Map<String, Object>>();
        int added = 0;
        var affected = new LinkedHashSet<String>();
        for (var info : discovered) {
            if (info == null || info.name() == null || info.name().isBlank()) continue;
            if (RESERVED_TOOL_NAMES.contains(info.name())) throw bad("工具名与保留工具冲突 " + info.name());
            var selected = selection.get(info.name());
            if (explicit && (selected == null || !selected.path("enabled").asBoolean(false))) continue;
            boolean readOnly = selected != null && selected.path("readOnly").asBoolean(false);
            boolean parallelSafe = selected != null && selected.path("parallelSafe").asBoolean(false);
            boolean cacheSuccess = selected != null && selected.path("cacheSuccess").asBoolean(false);
            boolean approved = selected != null && selected.path("approvedOperation").asBoolean(false);
            JsonNode schema = JSON.valueToTree(info.inputSchema() == null ? Map.of("type", "object") : info.inputSchema());
            var before = store.toolsForConnection(connectionId).stream()
                    .filter(t -> t.name().equals(info.name())).findFirst().orElse(null);
            var saved = store.appendToolRevision(connectionId, info.name(), info.description(),
                    schema, readOnly, parallelSafe, cacheSuccess, approved, connection.revision(), "active");
            boolean isNew = before == null || before.revision() != saved.revision();
            if (isNew) added++;
            for (var skill : store.latestSkills()) {
                if (skill.bindings().stream().anyMatch(b -> b.sourceId().equals(connectionId)
                        && b.toolName().equals(info.name()) && (before == null || b.toolRevision() != saved.revision())))
                    affected.add(skill.id());
            }
            var node = new LinkedHashMap<String, Object>();
            node.put("name", saved.name()); node.put("revision", saved.revision());
            node.put("description", saved.description()); node.put("readOnly", saved.readOnly());
            node.put("affected", isNew);
            resultTools.add(node);
        }
        return new ImportResult(connectionId, connection.revision(), resultTools.size(), added,
                resultTools, List.copyOf(affected),
                added == 0 ? "工具无变化" : "已生成新的工具修订；请在候选中核对受影响技能");
    }

    public ConnectionView revokeCredential(String connectionId, String actor, String sessionId) {
        var connection = store.connection(connectionId);
        if (connection == null) throw notFound("连接不存在");
        var revoked = store.setConnectionRevoked(connectionId, true);
        store.addReleaseEvent(null, "credential_revoked", actor, safeSession(sessionId), "",
                Map.of("connectionId", connectionId, "credentialVersion", revoked.credentialVersion()));
        try { projectConnections(); } catch (RuntimeException ignored) {}
        notifier.notifySkillChanged("platform");
        return connectionView(revoked);
    }

    // ---------- prompts ----------

    public PromptState savePrompt(String scope, String value, Integer baseRevision, String actor) {
        if (!Set.of("business", "chat").contains(scope)) throw bad("未知提示词范围");
        if (value == null) throw bad("缺少提示词内容");
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停写入与切换");
        int latest = latestPromptRevision(scope);
        if (baseRevision != null && baseRevision != latest) throw conflict("提示词版本已变化，请重读工作区");
        if (store.promptRevisions(scope).isEmpty()) store.appendPromptRevision(scope, "", "migration", true);
        int revision = store.appendPromptRevision(scope, value, actor, false);
        int base = activePromptRevision(scope) > 0 ? activePromptRevision(scope) : Math.max(1, latest);
        store.savePromptCandidate(scope, base, value);
        return promptState(scope);
    }

    private int latestPromptRevision(String scope) {
        var revisions = store.promptRevisions(scope);
        return revisions.isEmpty() ? 0 : ((Number) revisions.getLast().get("revision")).intValue();
    }

    public PromptState promptState(String scope) {
        if (!Set.of("business", "chat").contains(scope)) throw bad("未知提示词范围");
        int activeRev = activePromptRevision(scope);
        if (activeRev == 0 && store.promptRevisions(scope).isEmpty()) {
            store.appendPromptRevision(scope, "", "migration", true);
            activeRev = 1;
        }
        if (activeRev == 0) activeRev = latestPromptRevision(scope);
        String activeValue = store.promptValue(scope, activeRev);
        if (activeValue == null) activeValue = store.setting("platform_" + scope + "_prompt_raw", "");
        String effective = store.setting("platform_" + scope + "_prompt", "");
        if (effective.isBlank()) effective = "chat".equals(scope)
                ? SkillManifestCompiler.CHAT_DEFAULT : SkillManifestCompiler.BUSINESS_DEFAULT;
        return new PromptState(scope, activeRev == 0 ? null : activeRev, activeValue, effective,
                RuntimeManifest.sha256(effective), latestPromptRevision(scope),
                store.promptCandidate(scope), store.promptRevisions(scope));
    }

    // ---------- cases / suites ----------

    public List<CaseRevision> cases() {
        var list = new ArrayList<>(store.latestCases());
        return List.copyOf(list);
    }

    public List<CaseRevision> caseHistory(String caseId) {
        var history = store.caseRevisions(caseId);
        if (history.isEmpty()) throw notFound("用例不存在");
        return history;
    }

    public CaseRevision saveCase(CaseInput input) {
        if (input == null || input.caseId() == null || !input.caseId().matches("[A-Za-z0-9_-]{1,64}"))
            throw bad("用例编号无效");
        if (input.body() == null || !input.body().isObject()) throw bad("用例内容无效");
        var latest = store.latestCases().stream().filter(c -> c.caseId().equals(input.caseId())).findFirst().orElse(null);
        int expected = latest == null ? 1 : latest.revision() + 1;
        // baseRevision is the latest revision the author edited; new case uses 0.
        if (input.baseRevision() != null) {
            int current = latest == null ? 0 : latest.revision();
            if (input.baseRevision() != current) throw conflict("用例版本已变化，请重读");
        }
        ObjectNode body = (ObjectNode) input.body().deepCopy();
        body.put("caseId", input.caseId());
        var validated = validateCaseBody(input.caseId(), body);
        store.appendCaseRevision(new CaseRevision(input.caseId(), 0, validated, false, clock.getAsLong()), false);
        return store.latestCases().stream().filter(c -> c.caseId().equals(input.caseId())).findFirst().orElseThrow();
    }

    private JsonNode validateCaseBody(String caseId, JsonNode body) {
        var minimum = SkillPlatformEvaluation.CRITICAL.get(caseId);
        if (minimum != null) {
            if (!minimum.path("input").asText().equals(body.path("input").asText())
                    || !includes(body.path("assertions"), minimum.path("assertions")))
                throw bad("不能弱化最低回归用例断言");
        }
        ObjectNode doc = JSON.createObjectNode();
        var cases = doc.putArray("cases");
        cases.add(body);
        try {
            suites.save(doc);
        } catch (EvaluationSuiteStore.InvalidRow invalid) {
            throw bad(invalid.getMessage());
        } catch (IOException | SQLException e) { throw bad("用例格式无效"); }
        return body;
    }

    public CaseImportResult importCases(List<CaseInput> inputs) {
        if (inputs == null || inputs.isEmpty()) throw bad("没有可导入的用例");
        var errors = new ArrayList<Map<String, Object>>();
        var ids = new HashSet<String>();
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            int row = i + 1;
            if (input == null || input.caseId() == null || !input.caseId().matches("[A-Za-z0-9_-]{1,64}")) {
                errors.add(Map.of("row", row, "message", "用例编号无效")); continue;
            }
            if (!ids.add(input.caseId())) {
                errors.add(Map.of("row", row, "message", "用例编号重复: " + input.caseId())); continue;
            }
            if (input.body() == null || !input.body().isObject()) {
                errors.add(Map.of("row", row, "message", "用例内容无效")); continue;
            }
            ObjectNode body = (ObjectNode) input.body().deepCopy();
            body.put("caseId", input.caseId());
            try { validateCaseBody(input.caseId(), body); }
            catch (ResponseStatusException invalid) {
                errors.add(Map.of("row", row, "message", Objects.toString(invalid.getReason(), "用例格式无效")));
            }
        }
        if (!errors.isEmpty()) return new CaseImportResult(0, List.of(), List.copyOf(errors));
        var imported = new ArrayList<String>();
        for (var input : inputs) {
            ObjectNode body = (ObjectNode) input.body().deepCopy();
            body.put("caseId", input.caseId());
            store.appendCaseRevision(new CaseRevision(input.caseId(), 0, body, false, clock.getAsLong()), false);
            imported.add(input.caseId());
        }
        return new CaseImportResult(imported.size(), List.copyOf(imported), List.of());
    }

    public CaseRevision archiveCase(String caseId, boolean archived) {
        var latest = store.latestCases().stream().filter(c -> c.caseId().equals(caseId)).findFirst().orElse(null);
        if (latest == null) throw notFound("用例不存在");
        store.setCaseArchived(caseId, archived);
        return store.latestCases().stream().filter(c -> c.caseId().equals(caseId)).findFirst().orElseThrow();
    }

    private static boolean includes(JsonNode actual, JsonNode minimum) {
        if (minimum.isObject()) {
            for (var it = minimum.fields(); it.hasNext(); ) {
                var field = it.next();
                if (!includes(actual.path(field.getKey()), field.getValue())) return false;
            }
            return actual.isObject();
        }
        if (minimum.isArray()) {
            var values = new HashSet<JsonNode>();
            actual.forEach(values::add);
            for (var v : minimum) if (!values.contains(v)) return false;
            return actual.isArray();
        }
        return minimum.equals(actual);
    }

    // ---------- preview (shared compiler with gateway/evaluation) ----------

    SkillManifestCompiler.Compiled compileTrial(SkillRevision skill) {
        var active = activeManifest();
        if (active == null || skill.builtin() || "chat".equals(skill.range()))
            throw conflict("此范围不支持业务技能试跑");
        ObjectNode changes = JSON.createObjectNode();
        changes.putArray("skills").addObject().put("id", skill.id()).put("revision", skill.revision()).put("action", "update");
        var sources = changes.putArray("connections");
        skill.bindings().stream().map(ToolBinding::sourceId).distinct().forEach(sources::add);
        return compiler.compile(active, rawPrompt("business"), rawPrompt("chat"), changes, 0, "preview",
                active.buildSha(), active.searchProvider(), active.policy(), active.model());
    }

    public PreviewResult preview(PreviewRequest request) {
        if (request == null || request.input() == null) throw bad("缺少预览输入");
        RuntimeManifest manifest;
        String business;
        String chat;
        List<String> blockers = List.of();
        if (request.candidateHash() != null && !request.candidateHash().isBlank()) {
            var candidate = store.candidate(request.candidateHash());
            if (candidate == null) throw notFound("候选不存在");
            manifest = candidate.manifest();
            business = promptForManifest(manifest, "business");
            chat = promptForManifest(manifest, "chat");
            blockers = candidate.blockers();
        } else if (request.explicitSkillId() != null && !request.explicitSkillId().isBlank()) {
            var active = activeManifest();
            if (active == null) throw conflict("缺少生效基线");
            ObjectNode changes = JSON.createObjectNode();
            changes.putArray("skills").addObject().put("id", request.explicitSkillId()).put("action", "update");
            var compiled = compiler.compile(active, rawPrompt("business"), rawPrompt("chat"), changes, 0, "preview",
                    active.buildSha(), active.searchProvider(), active.policy(), active.model());
            manifest = compiled.manifest();
            business = compiled.businessPrompt();
            chat = compiled.chatPrompt();
            blockers = compiled.blockers();
        } else {
            manifest = desiredManifest();
            if (manifest == null) throw conflict("缺少生效清单");
            business = promptForManifest(manifest, "business");
            chat = promptForManifest(manifest, "chat");
        }
        var sources = manifest.sources();
        var available = new LinkedHashMap<String, FunctionTool>();
        for (var source : sources) {
            if (!"llm".equals(source.scope()) || !source.connected()) continue;
            for (var tool : source.tools()) available.put(source.id() + "/" + tool.name(), tool);
        }
        SkillRouter.Context routeContext = routeContext(request.context(), request.explicitSkillId());
        var assembled = SkillRequestAssembler.assemble("llm", request.input(), routeContext, business, "",
                "", manifest.skills(), manifest.routes(), manifest.grants(), sources, available);
        List<Map<String, Object>> tools = new ArrayList<>();
        for (var tool : assembled.tools()) {
            var node = new LinkedHashMap<String, Object>();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.put("parametersJson", tool.parametersJson());
            tools.add(node);
        }
        String maskedPrompt = StudioEvidence.mask(assembled.prompt());
        ObjectNode requestBody = JSON.createObjectNode();
        requestBody.put("prompt", assembled.prompt());
        requestBody.set("tools", JSON.valueToTree(assembled.tools().stream().map(t -> Map.of(
                "name", t.name(), "description", t.description(), "parametersJson", t.parametersJson())).toList()));
        String hash = RuntimeManifest.sha256(canonical(requestBody));
        String preview = StudioEvidence.mask(canonical(requestBody));
        return new PreviewResult(assembled.decision().kind().name(), assembled.reason(), assembled.range(),
                assembled.skillId(), assembled.decision().skillId(), maskedPrompt, tools,
                assembled.allowedKeys(), hash, preview, List.copyOf(blockers));
    }

    /** Chat-scope preview shares the same assembler but never mixes business tools/rules. */
    public PreviewResult previewChat(PreviewRequest request) {
        if (request == null) throw bad("缺少聊天预览请求");
        RuntimeManifest manifest;
        String business;
        String chat;
        List<String> blockers = List.of();
        if (request.candidateHash() != null && !request.candidateHash().isBlank()) {
            var candidate = store.candidate(request.candidateHash());
            if (candidate == null) throw notFound("候选不存在");
            manifest = candidate.manifest();
            business = promptForManifest(manifest, "business");
            chat = promptForManifest(manifest, "chat");
            blockers = candidate.blockers();
        } else if (store.promptCandidate("chat") != null) {
            var active = activeManifest();
            if (active == null) throw conflict("缺少生效基线");
            ObjectNode changes = JSON.createObjectNode();
            changes.putArray("prompts").add("chat");
            var compiled = compiler.compile(active, rawPrompt("business"), rawPrompt("chat"), changes, 0, "preview",
                    active.buildSha(), active.searchProvider(), active.policy(), active.model());
            manifest = compiled.manifest();
            business = compiled.businessPrompt();
            chat = compiled.chatPrompt();
            blockers = compiled.blockers();
        } else {
            manifest = desiredManifest();
            if (manifest == null) throw conflict("缺少生效清单");
            business = promptForManifest(manifest, "business");
            chat = promptForManifest(manifest, "chat");
        }
        var available = new LinkedHashMap<String, FunctionTool>();
        for (var source : manifest.chatSources()) {
            if (!source.connected()) continue;
            for (var tool : source.tools()) available.put(source.id() + "/" + tool.name(), tool);
        }
        var assembled = SkillRequestAssembler.assemble("chat", "", null, business, chat, "",
                manifest.skills(), manifest.routes(), manifest.grants(), manifest.chatSources(), available);
        var tools = new ArrayList<Map<String, Object>>();
        tools.add(Map.of("name", "exit_chat", "description", "仅当用户明确要退出或结束当前闲聊会话时调用",
                "parametersJson", "{\"type\":\"object\",\"properties\":{}}"));
        for (var tool : assembled.tools()) {
            if (tools.stream().anyMatch(t -> tool.name().equals(t.get("name")))) continue;
            var node = new LinkedHashMap<String, Object>();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.put("parametersJson", tool.parametersJson());
            tools.add(node);
        }
        String maskedPrompt = StudioEvidence.mask(assembled.prompt());
        ObjectNode body = JSON.createObjectNode();
        body.put("scope", "chat");
        body.put("prompt", assembled.prompt());
        body.set("tools", JSON.valueToTree(tools));
        String hash = RuntimeManifest.sha256(canonical(body));
        return new PreviewResult("CHAT", "chat_scope", "chat", assembled.skillId(), assembled.skillId(),
                maskedPrompt, tools, assembled.allowedKeys(), hash, StudioEvidence.mask(canonical(body)),
                List.copyOf(blockers));
    }

    @SuppressWarnings("unchecked")
    private static SkillRouter.Context routeContext(Map<String, Object> attrs, String explicitSkillId) {
        if (attrs == null) attrs = Map.of();
        String conversation = String.valueOf(attrs.getOrDefault("conversationId", "preview"));
        String previousConversation = String.valueOf(attrs.getOrDefault("previousConversationId", conversation));
        String previousRange = String.valueOf(attrs.getOrDefault("previousRange", ""));
        boolean contextValid = Boolean.TRUE.equals(attrs.get("contextValid"));
        String previousInput = String.valueOf(attrs.getOrDefault("previousInput", ""));
        boolean chatEvent = Boolean.TRUE.equals(attrs.get("chatEvent"));
        String explicitRange = attrs.get("explicitRange") == null ? null : String.valueOf(attrs.get("explicitRange"));
        String explicitSkill = explicitSkillId != null ? explicitSkillId
                : attrs.get("explicitSkillId") == null ? null : String.valueOf(attrs.get("explicitSkillId"));
        return new SkillRouter.Context(conversation, previousConversation, previousRange, contextValid,
                previousInput, false, chatEvent, explicitRange, explicitSkill, List.of());
    }

    // ---------- candidates ----------

    public CandidateView createCandidate(ChangeRequest request) {
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停切换");
        var active = activeManifest();
        if (active == null) throw conflict("缺少当前生效清单");
        long baseSeq = activeReleaseSeq();
        if (request == null || request.changes() == null || !request.changes().isObject())
            throw bad("缺少候选变更");
        if (request.baseReleaseSeq() != null && request.baseReleaseSeq() != baseSeq)
            throw conflict("基线已变化，请基于最新生效版本重新建立候选");
        JsonNode changes = normalizeChanges(request.changes());
        RuntimeManifest candidateManifest;
        String businessPrompt;
        String chatPrompt;
        JsonNode dependency;
        List<String> blockers;
        if (changes.has("rollbackTo")) {
            long targetSeq = changes.path("rollbackTo").asLong(-1);
            var target = store.release(targetSeq);
            if (target == null) throw bad("回滚目标不存在");
            var targetManifest = parseManifest(target.manifestJson());
            if (targetManifest == null) throw conflict("回滚目标清单不可用");
            blockers = rollbackCompatibility(targetManifest, active);
            String rawB = rawPrompt("business");
            String rawC = rawPrompt("chat");
            businessPrompt = rawB.isBlank() ? SkillManifestCompiler.BUSINESS_DEFAULT : rawB;
            chatPrompt = rawC.isBlank() ? SkillManifestCompiler.CHAT_DEFAULT : rawC;
            // Use the historical release's effective prompts when available, not the current ones.
            String metaJson = store.setting("platform_release_meta_" + targetSeq, "");
            if (!metaJson.isBlank()) {
                try {
                    var meta = JSON.readTree(metaJson).path("prompts");
                    if (meta.hasNonNull("business")) businessPrompt = meta.path("business").asText(businessPrompt);
                    if (meta.hasNonNull("chat")) chatPrompt = meta.path("chat").asText(chatPrompt);
                } catch (IOException ignored) {}
            }
            candidateManifest = targetManifest.withRelease(0, "candidate");
            ObjectNode dep = JSON.createObjectNode();
            dep.put("baseHash", active.contentHash());
            dep.put("candidateHash", candidateManifest.contentHash());
            dep.put("businessPromptHash", RuntimeManifest.sha256(businessPrompt));
            dep.put("chatPromptHash", RuntimeManifest.sha256(chatPrompt));
            dep.put("evaluatorVersion", SkillManifestCompiler.EVALUATOR_VERSION);
            dep.put("model", active.model());
            dep.put("routingVersion", "router-v1");
            dep.put("rollbackTo", targetSeq);
            dep.set("changes", changes);
            dep.set("prompts", JSON.valueToTree(Map.of("business", businessPrompt, "chat", chatPrompt)));
            dependency = dep;
        } else {
            String rawB = rawPrompt("business");
            String rawC = rawPrompt("chat");
            var compiled = compiler.compile(active, rawB, rawC, changes, 0, "candidate",
                    active.buildSha(), active.searchProvider(), active.policy(), active.model());
            candidateManifest = compiled.manifest();
            businessPrompt = compiled.businessPrompt();
            chatPrompt = compiled.chatPrompt();
            dependency = compiled.dependency();
            blockers = compiled.blockers();
        }
        String dependencyHash = RuntimeManifest.sha256(canonical(dependency));
        String candidateHash = RuntimeManifest.sha256(canonical(Map.of(
                "manifest", candidateManifest.contentHash(), "dependency", dependencyHash)));
        storeManifestArtifacts(candidateManifest, businessPrompt, chatPrompt);
        var candidate = new Candidate(candidateHash, baseSeq, active.contentHash(), candidateManifest, changes,
                dependency, blockers.isEmpty() ? "pending_test" : "blocked", blockers,
                clock.getAsLong(), clock.getAsLong());
        store.saveCandidate(candidate);
        return candidateView(store.candidate(candidateHash));
    }

    private static JsonNode normalizeChanges(JsonNode raw) {
        ObjectNode out = JSON.createObjectNode();
        if (raw.has("initial")) out.put("initial", raw.path("initial").asBoolean());
        if (raw.has("rollbackTo")) out.put("rollbackTo", raw.path("rollbackTo").asLong());
        ArrayNode skills = out.putArray("skills");
        for (var item : raw.path("skills")) {
            if (item.isTextual()) {
                String value = item.asText();
                String action = "update"; String id = value;
                int colon = value.indexOf(':');
                if (colon > 0) { action = value.substring(0, colon); id = value.substring(colon + 1); }
                skills.addObject().put("id", id).put("action", action);
            } else if (item.isObject()) {
                var copy = (ObjectNode) item.deepCopy();
                if (!copy.hasNonNull("action")) copy.put("action", "update");
                skills.add(copy);
            }
        }
        ArrayNode prompts = out.putArray("prompts");
        for (var item : raw.path("prompts")) {
            if (item.isTextual()) prompts.add(item.asText());
            else if (item.isObject()) prompts.add(item.deepCopy());
        }
        ArrayNode connections = out.putArray("connections");
        for (var item : raw.path("connections")) {
            if (item.isTextual()) connections.add(item.asText());
            else if (item.isObject()) connections.add(item.deepCopy());
        }
        ArrayNode tools = out.putArray("tools");
        for (var item : raw.path("tools")) tools.add(item.deepCopy());
        raw.fieldNames().forEachRemaining(name -> {
            if (!Set.of("skills", "prompts", "connections", "tools", "rollbackTo", "initial").contains(name))
                ((ObjectNode) out).set(name, raw.get(name).deepCopy());
        });
        return out;
    }

    private List<String> rollbackCompatibility(RuntimeManifest target, RuntimeManifest current) {
        var blockers = new ArrayList<String>();
        if (current != null && !Objects.equals(target.buildSha(), current.buildSha()))
            blockers.add("build_incompatible");
        var sources = new ArrayList<RuntimeManifest.Source>();
        sources.addAll(target.sources());
        sources.addAll(target.chatSources());
        for (var source : sources) {
            var connection = store.connection(source.id());
            if (connection == null || connection.revoked() || connection.mcpUrl().isBlank()
                    || !connection.enabled()) {
                blockers.add("rollback_dependency_unavailable:" + source.id());
            }
        }
        for (var skill : target.skills()) {
            for (var binding : skill.bindings()) {
                var tool = store.tool(binding.sourceId(), binding.toolName(), (int) binding.toolRevision());
                var connection = store.connection(binding.sourceId());
                if (tool == null || connection == null || connection.revoked()) {
                    blockers.add("rollback_tool_revision_unavailable:" + skill.id() + ":" + binding.key());
                }
            }
        }
        return blockers;
    }

    public CandidateView candidateView(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw notFound("候选不存在");
        return candidateView(candidate);
    }

    private CandidateView candidateView(Candidate candidate) {
        var readiness = evaluation.readiness(candidate);
        String status = !candidate.blockers().isEmpty() || !readiness.blockers().isEmpty() ? "blocked"
                : readiness.ready() ? "ready_to_confirm" : "pending_test";
        var routeSummary = new LinkedHashMap<String, Object>();
        for (var route : candidate.manifest().routes()) routeSummary.put(route.range(),
                Map.of("skillId", route.skillId(), "revision", route.skillRevision()));
        return new CandidateView(candidate, evaluation.dependencyHash(candidate), readiness, routeSummary);
    }

    public List<CandidateView> candidates() {
        var list = new ArrayList<CandidateView>();
        for (var c : store.candidates()) list.add(candidateView(c));
        return list;
    }

    // ---------- confirmation / release / recovery ----------

    /** Persist only a non-sensitive session identifier, never a raw cookie or session token. */
    private static String safeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "";
        String value = sessionId.strip();
        if (value.matches("sess-[0-9a-f]{16}")) return value;
        if (value.length() > 64) value = RuntimeManifest.sha256(value).substring(0, 32);
        return "sess-" + RuntimeManifest.sha256(value).substring(0, 16);
    }

    // A binary update changes the attested digest even if all published inputs are identical.
    // Keep the old release immutable and require the normal per-instance receipt for the new one.
    synchronized ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        var active = activeManifest();
        var prior = store.release(seq);
        if (!migrationAllowed() || runtime == null || seq <= 0 || prior == null || !"active".equals(prior.status())
                || store.latestReleaseSeq() != seq || activeReleaseSeq() != seq || active == null
                || !active.contentHash().equals(prior.contentHash())
                || !active.contentHash().equals(desiredManifest().contentHash()))
            throw conflict("必须先核对当前生效版本");
        var installed = runtime.installation();
        var targets = prior.targets().stream().map(TargetView::instanceId).toList();
        if (targets.size() != 1 || !targets.equals(runtime.instanceIds()) || installed == null
                || !targets.contains(installed.instanceId()) || !Objects.equals(expectedBuild, installed.buildSha())
                || !sameReleaseNewBuild(active, installed))
            throw conflict("仅允许同一实例、同一发布内容的网关构建更新");
        var next = seq + 1;
        var id = "build-" + next + "-" + expectedBuild.substring(0, 8);
        var manifest = installed.withRelease(next, id);
        var business = promptForManifest(active, "business");
        var chat = promptForManifest(active, "chat");
        storeManifestArtifacts(manifest, business, chat);
        String reason = "更新网关构建，保留已发布技能及工具";
        var release = store.createRelease(id, seq, active.contentHash(), manifest.contentHash(),
                manifest.contentHash(), canonical(manifest), "confirmed", null, reason, actor, safeSession(session),
                null, null, targets);
        if (release.seq() != next) throw conflict("发布序号变化，请重新核对");
        store.setReleaseConfirmed(next, clock.getAsLong());
        store.setSetting("platform_desired_manifest", canonical(manifest));
        store.setSetting("platform_desired_release_seq", Long.toString(next));
        store.addReleaseEvent(next, "build_confirmed", actor, safeSession(session), reason,
                Map.of("oldBuild", active.buildSha(), "newBuild", expectedBuild, "targets", targets));
        notifier.notifySkillChanged("platform");
        return refreshReceipts(next);
    }

    static boolean sameReleaseNewBuild(RuntimeManifest active, RuntimeManifest installed) {
        return active.intact() && installed.intact() && active.releaseSeq() > 0
                && installed.releaseSeq() == active.releaseSeq() && active.releaseId().equals(installed.releaseId())
                && "ok".equals(installed.lastRefreshStatus()) && !active.buildSha().equals(installed.buildSha())
                && active.promptHash().equals(installed.promptHash()) && active.chatPromptHash().equals(installed.chatPromptHash())
                && active.modelHash().equals(installed.modelHash()) && active.policyHash().equals(installed.policyHash())
                && active.catalogHash().equals(installed.catalogHash());
    }

    public synchronized ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed()))
            throw bad("请先主动勾选并确认候选摘要、证据、影响与目标实例");
        if (!migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停切换");
        String key = request.idempotencyKey();
        if (key != null && !key.isBlank()) {
            var existing = store.releaseByIdempotency(key);
            if (existing != null) {
                if (!candidateHash.equals(existing.candidateHash())) throw conflict("确认标识已用于其他候选");
                return existing;
            }
        }
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw notFound("候选不存在");
        var active = activeManifest();
        if (active == null) throw conflict("缺少当前生效清单");
        long activeSeq = activeReleaseSeq();
        if (!active.contentHash().equals(candidate.baseHash()) || candidate.baseReleaseSeq() != activeSeq)
            throw conflict("基线已变化，请重跑全量评测");
        if (!bookkeepingReleaseAllowed()) throw conflict("存在待核实或部分生效发布，已冻结普通发布与回滚");
        // Recompile the same explicit diff from current objects: used binding/rule/prompt/tool
        // changes invalidate old evidence, unrelated drafts do not participate.
        if (!candidate.changes().has("rollbackTo")) {
            var compiled = compiler.compile(active, rawPrompt("business"), rawPrompt("chat"), candidate.changes(),
                    0, "candidate", active.buildSha(), active.searchProvider(), active.policy(), active.model());
            String currentDependency = compiled.dependencyHash();
            if (!compiled.manifest().contentHash().equals(candidate.manifest().contentHash())
                    || !currentDependency.equals(evaluation.dependencyHash(candidate)))
                throw conflict("候选引用的规则、工具、提示词或模型参数已变化，旧证据已失效");
            if (!compiled.blockers().isEmpty())
                throw conflict("候选配置无效：" + String.join("; ", compiled.blockers()));
        }
        var readiness = evaluation.readiness(candidate);
        if (!readiness.ready())
            throw precondition("证据不足或已失效：" + String.join("; ", readiness.blockers()));
        if (runtime == null) throw conflict("无法核实目标实例");
        var status = runtime.status();
        if (!"active".equals(status.state()) || status.instances().isEmpty())
            throw conflict("目标实例未处于一致生效基线");
        RuntimeManifest installedBaseline = null;
        if (activeSeq == 0) {
            try { installedBaseline = runtime.installation(); } catch (RuntimeException ignored) {}
        }
        var targets = new TreeSet<String>();
        for (var receipt : status.instances()) {
            boolean hashMatch = active.contentHash().equals(receipt.contentHash())
                    || (activeSeq == 0 && installedBaseline != null
                        && installedBaseline.contentHash().equals(receipt.contentHash()));
            boolean buildMatch = active.buildSha().equals(receipt.buildSha())
                    || (activeSeq == 0 && installedBaseline != null
                        && installedBaseline.buildSha().equals(receipt.buildSha()));
            if (!"active".equals(receipt.state()) || !hashMatch || !buildMatch)
                throw conflict("目标实例摘要或构建与基线不一致: " + receipt.instanceId());
            if (!targets.add(receipt.instanceId())) throw conflict("目标实例重复: " + receipt.instanceId());
        }
        if (request.targetIds() != null && !request.targetIds().isEmpty()
                && !new TreeSet<>(request.targetIds()).equals(targets))
            throw conflict("目标成员已变化，请重新核对并确认");
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "rel-" + seq + "-" + candidateHash.substring(0, 8);
        var releaseManifest = candidate.manifest().withRelease(seq, releaseId);
        var prompts = Map.of("business", promptForManifest(candidate.manifest(), "business"),
                "chat", promptForManifest(candidate.manifest(), "chat"));
        storeManifestArtifacts(releaseManifest, prompts.get("business"), prompts.get("chat"));
        store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                "prompts", prompts, "candidateHash", candidateHash, "baselineHash", active.contentHash(),
                "dependencyHash", evaluation.dependencyHash(candidate))));
        long now = clock.getAsLong();
        var release = store.createRelease(releaseId, activeSeq, active.contentHash(), candidateHash,
                releaseManifest.contentHash(), canonical(releaseManifest), "confirmed", null,
                request.reason() == null ? "" : request.reason(), request.actor() == null ? "" : request.actor(),
                safeSession(request.sessionId()), key, candidateHash, List.copyOf(targets));
        if (release.seq() != seq) {
            // Single manager process; still verify and fix the embedded sequence if needed.
            releaseManifest = releaseManifest.withRelease(release.seq(), releaseId);
        }
        store.setReleaseConfirmed(release.seq(), now);
        store.setSetting("platform_desired_manifest", canonical(releaseManifest));
        store.setSetting("platform_desired_release_seq", Long.toString(release.seq()));
        updateRawPrompts(candidate.changes(), prompts);
        projectConnections();
        store.addReleaseEvent(release.seq(), "confirmed", request.actor(), safeSession(request.sessionId()),
                request.reason(), Map.of("candidateHash", candidateHash, "baselineHash", active.contentHash(),
                        "afterHash", releaseManifest.contentHash(), "reportSetHash",
                        RuntimeManifest.sha256(canonical(readiness.evidence().stream().map(EvidenceView::reportSeq).sorted().toList())),
                        "targets", List.copyOf(targets), "taskId", Objects.toString(readiness.taskId(), "")));
        notifier.notifySkillChanged("platform");
        refreshReceipts(release.seq());
        return store.release(release.seq());
    }

    private void updateRawPrompts(JsonNode changes, Map<String, String> prompts) {
        if (changes != null) {
            for (var prompt : changes.path("prompts")) {
                String scope = prompt.isObject() ? prompt.path("id").asText() : prompt.asText();
                if (Set.of("business", "chat").contains(scope)) {
                    int latest = latestPromptRevision(scope);
                    String value = latest > 0 ? store.promptValue(scope, latest) : null;
                    if (value == null) {
                        var candidate = store.promptCandidate(scope);
                        value = candidate == null ? rawPrompt(scope) : candidate.value();
                    }
                    store.setSetting("platform_" + scope + "_prompt_raw", value);
                    if (latest > 0) store.setSetting("platform_" + scope + "_active_revision", Integer.toString(latest));
                }
            }
        }
        store.setSetting("platform_business_prompt", prompts.get("business"));
        store.setSetting("platform_chat_prompt", prompts.get("chat"));
        store.setSetting("platform_business_prompt_raw", rawPromptFromEffective("business", prompts.get("business")));
        store.setSetting("platform_chat_prompt_raw", rawPromptFromEffective("chat", prompts.get("chat")));
    }

    private String rawPromptFromEffective(String scope, String effective) {
        String raw = store.setting("platform_" + scope + "_prompt_raw", null);
        if (raw != null) return raw;
        int active = activePromptRevision(scope);
        String value = active > 0 ? store.promptValue(scope, active) : null;
        return value != null ? value : "";
    }

    private boolean bookkeepingReleaseAllowed() {
        var releases = store.releases();
        if (releases.isEmpty()) return true;
        var latest = releases.getFirst();
        long active = activeReleaseSeq();
        if (latest.seq() <= active) return true;
        return "active".equals(latest.status());
    }

    public synchronized ReleaseView refreshReceipts(long seq) {
        var release = store.release(seq);
        if (release == null) return null;
        if ("active".equals(release.status()) || seq != store.latestReleaseSeq()) return release;
        if (runtime == null) return release;
        var desired = parseManifest(release.manifestJson());
        if (desired == null) return release;
        var fixedTargets = release.targets().stream().map(TargetView::instanceId).toList();
        var status = runtime.status();
        var receipts = status.instances() == null ? List.<RuntimeManifestClient.Receipt>of() : status.instances();
        var anomalies = new ArrayList<String>();
        var byId = new LinkedHashMap<String, RuntimeManifestClient.Receipt>();
        for (var receipt : receipts) {
            if (byId.putIfAbsent(receipt.instanceId(), receipt) != null) {
                anomalies.add("duplicate_instance:" + receipt.instanceId());
                byId.remove(receipt.instanceId());
            }
            if (!fixedTargets.contains(receipt.instanceId()))
                anomalies.add("unexpected_instance:" + receipt.instanceId());
        }
        int activeCount = 0;
        boolean anyVerified = false;
        boolean allUnverified = true;
        boolean anyMismatch = false;
        var states = new LinkedHashMap<String, Object>();
        for (var target : fixedTargets) {
            var receipt = byId.get(target);
            var existing = release.targets().stream().filter(t -> t.instanceId().equals(target)).findFirst().orElse(null);
            var desiredSeq = existing == null ? seq : existing.desiredSeq();
            var desiredHash = existing == null ? desired.contentHash() : existing.desiredHash();
            var desiredReleaseId = existing == null ? release.releaseId() : existing.desiredReleaseId();
            String state; String reason = ""; String observedHash = ""; long observedSeq = 0; String build = "";
            long lastObserved = clock.getAsLong();
            if (receipt == null) {
                state = "unverified"; reason = "missing_instance";
            } else {
                observedHash = receipt.contentHash() == null ? "" : receipt.contentHash();
                observedSeq = receipt.releaseSeq();
                build = receipt.buildSha() == null ? "" : receipt.buildSha();
                if (Set.of("unverified", "unreachable").contains(receipt.state())) {
                    state = "unverified"; reason = receipt.reason().isBlank() ? "unreachable" : receipt.reason();
                    lastObserved = receipt.releaseSeq() > 0 ? clock.getAsLong() : 0;
                } else if (receipt.releaseSeq() > desiredSeq) {
                    state = "mismatch"; reason = "future_release_version"; anyMismatch = true;
                } else if (receipt.releaseSeq() < desiredSeq) {
                    state = "pending"; reason = "stale_release_seq";
                } else if (!desired.contentHash().equals(observedHash)) {
                    state = "mismatch"; reason = "hash_mismatch"; anyMismatch = true;
                } else if (!desired.buildSha().equals(build)) {
                    state = "unverified"; reason = "build_mismatch";
                } else if (!"active".equals(receipt.state()) && !"observed".equals(receipt.state())) {
                    state = "pending"; reason = receipt.reason().isBlank() ? "not_active" : receipt.reason();
                } else {
                    state = "active";
                }
            }
            if ("active".equals(state)) activeCount++;
            if ("pending".equals(state) || "active".equals(state) || "mismatch".equals(state)) anyVerified = true;
            if (!"unverified".equals(state)) allUnverified = false;
            states.put(target, state + (reason.isBlank() ? "" : ":" + reason));
            store.saveTarget(seq, new TargetView(target, desiredHash, desiredSeq, desiredReleaseId, state,
                    observedHash, observedSeq, build, reason, lastObserved,
                    "active".equals(state) ? desiredSeq : 0, "active".equals(state) ? desiredHash : ""));
        }
        boolean allActive = !fixedTargets.isEmpty() && activeCount == fixedTargets.size() && anomalies.isEmpty();
        String nextStatus;
        if (allActive) nextStatus = "active";
        else if ("recovering".equals(release.status())) nextStatus = "recovering";
        else if (activeCount > 0 || anyMismatch || !anomalies.isEmpty()) nextStatus = "partial";
        else if (allUnverified) nextStatus = "unverified";
        else nextStatus = "pending";
        boolean changed = !nextStatus.equals(release.status());
        if (allActive) {
            var candidate = store.candidate(release.candidateHash());
            if (candidate != null) {
                for (var change : candidate.changes().path("skills")) {
                    String id = change.path("id").asText();
                    if (!id.isBlank()) store.setSkillStatus(id, switch (change.path("action").asText()) {
                        case "disable" -> "disabled";
                        case "delete" -> "deleted";
                        default -> "active";
                    });
                }
            }
            store.updateReleaseStatus(seq, "active", clock.getAsLong());
            store.setSetting("platform_active_manifest", canonical(desired));
            store.setSetting("platform_active_release_seq", Long.toString(seq));
            store.setSetting("platform_active_release_id", release.releaseId());
            store.setSetting("platform_desired_manifest", canonical(desired));
            store.setSetting("platform_desired_release_seq", Long.toString(seq));
            applyReleasePrompts(seq, desired);
            projectConnections();
            if (changed) store.addReleaseEvent(seq, "active", "", "", "", Map.of("contentHash", desired.contentHash(),
                    "releaseId", release.releaseId()));
        } else {
            store.updateReleaseStatus(seq, nextStatus, null);
            if (changed) store.addReleaseEvent(seq, "receipt_status", "", "", "", Map.of("status", nextStatus,
                    "targets", states, "anomalies", anomalies));
        }
        if (!anomalies.isEmpty() && changed) store.addReleaseEvent(seq, "anomaly", "", "", "",
                Map.of("anomalies", anomalies, "targets", states));
        return store.release(seq);
    }

    private void applyReleasePrompts(long seq, RuntimeManifest manifest) {
        String metaJson = store.setting("platform_release_meta_" + seq, "");
        String business = promptForManifest(manifest, "business");
        String chat = promptForManifest(manifest, "chat");
        if (!metaJson.isBlank()) {
            try {
                var meta = JSON.readTree(metaJson).path("prompts");
                if (meta.hasNonNull("business")) business = meta.path("business").asText(business);
                if (meta.hasNonNull("chat")) chat = meta.path("chat").asText(chat);
            } catch (IOException ignored) {}
        }
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        // Keep legacy prompt settings in sync for any old read path.
        store.setSetting("system_prompt", business);
        store.setSetting("chat_system_prompt", chat);
        store.setSetting("studio_prompt", "");
    }

    private void projectConnections() {
        for (var connection : store.connections()) {
            legacy.upsert(new SkillRecord(connection.id(), connection.name(), connection.description(),
                    connection.scope(), connection.mcpUrl(), connection.authHeader(),
                    connection.revoked() ? "" : connection.authValue(), connection.toolsJson(),
                    connection.enabled() && !connection.revoked(), connection.revision(),
                    connection.capabilities()));
        }
    }

    public ReleaseView retryRelease(long seq) {
        var release = store.release(seq);
        if (release == null) throw notFound("发布不存在");
        if ("active".equals(release.status())) return release;
        if (store.latestReleaseSeq() != seq)
            throw conflict("只能重试当前期望发布");
        store.addReleaseEvent(seq, "retry", "", "", "", Map.of("releaseId", release.releaseId()));
        notifier.notifySkillChanged("platform");
        return refreshReceipts(seq);
    }

    public synchronized ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed()))
            throw bad("恢复前需要主动确认原因与前置检查");
        if (request.reason() == null || request.reason().isBlank()) throw bad("恢复必须填写原因");
        var failed = store.release(failedSeq);
        if (failed == null) throw notFound("失败发布不存在");
        if (store.latestReleaseSeq() != failedSeq) throw conflict("只能恢复当前失败发布");
        if ("active".equals(failed.status())) throw conflict("发布已生效，无需失败恢复；请使用正常回滚");
        if (failureInProgressBlocked()) throw conflict("当前发布尚未达到可恢复状态");
        long parentSeq = failed.parentSeq() == null ? activeReleaseSeq() : failed.parentSeq();
        RuntimeManifest predecessor = parentSeq > 0
                ? parseManifest(Objects.requireNonNull(store.release(parentSeq)).manifestJson())
                : manifestForHash(failed.baseHash());
        if (predecessor == null) throw conflict("缺少直接前序清单，需要人工核对");
        if (!predecessor.contentHash().equals(failed.baseHash()))
            throw conflict("直接前序摘要不匹配，可能已被篡改");
        if (!predecessor.intact()) throw conflict("直接前序清单完整性校验失败");
        var blockers = rollbackCompatibility(predecessor, predecessor);
        if (!blockers.isEmpty()) throw conflict("前序依赖不可用：" + String.join("; ", blockers));
        if (runtime == null) throw conflict("无法核实目标实例");
        var status = runtime.status();
        var expectedTargets = failed.targets().stream().map(TargetView::instanceId).sorted().toList();
        var observedTargets = status.instances().stream().map(RuntimeManifestClient.Receipt::instanceId)
                .sorted().toList();
        if (expectedTargets.isEmpty() || !observedTargets.equals(expectedTargets) || new HashSet<>(observedTargets).size() != observedTargets.size())
            throw conflict("目标成员已漂移，停止自动恢复");
        for (var receipt : status.instances()) {
            if (Set.of("unverified", "unreachable").contains(receipt.state())) continue;
            boolean isPredecessor = predecessor.contentHash().equals(receipt.contentHash())
                    && receipt.releaseSeq() == parentSeq;
            boolean isFailed = failed.contentHash().equals(receipt.contentHash())
                    && receipt.releaseSeq() == failed.seq();
            if (!isPredecessor && !isFailed)
                throw conflict("实例 " + receipt.instanceId() + " 处于第三版本，需要人工核对");
        }
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "recover-" + failedSeq + "-" + predecessor.contentHash().substring(0, 8) + "-" + seq;
        var recoveryManifest = predecessor.withRelease(seq, releaseId);
        var business = promptForManifest(predecessor, "business");
        var chat = promptForManifest(predecessor, "chat");
        String metaJson = store.setting("platform_release_meta_" + parentSeq, "");
        if (!metaJson.isBlank()) {
            try {
                var meta = JSON.readTree(metaJson).path("prompts");
                if (meta.hasNonNull("business")) business = meta.path("business").asText(business);
                if (meta.hasNonNull("chat")) chat = meta.path("chat").asText(chat);
            } catch (IOException ignored) {}
        }
        storeManifestArtifacts(recoveryManifest, business, chat);
        store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                "prompts", Map.of("business", business, "chat", chat),
                "candidateHash", predecessor.contentHash(), "baselineHash", failed.contentHash(),
                "dependencyHash", "", "recoveryOf", failedSeq, "predecessorSeq", parentSeq)));
        var targets = failed.targets().stream().map(TargetView::instanceId).toList();
        var created = store.createRelease(releaseId, failedSeq, failed.contentHash(), predecessor.contentHash(),
                recoveryManifest.contentHash(), canonical(recoveryManifest), "recovering", parentSeq,
                request.reason(), request.actor() == null ? "" : request.actor(),
                safeSession(request.sessionId()), null, null, targets);
        if (created.seq() != seq) recoveryManifest = recoveryManifest.withRelease(created.seq(), releaseId);
        store.setSetting("platform_desired_manifest", canonical(recoveryManifest));
        store.setSetting("platform_desired_release_seq", Long.toString(created.seq()));
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        store.addReleaseEvent(created.seq(), "recovery_requested", request.actor(), safeSession(request.sessionId()),
                request.reason(), Map.of("failedReleaseSeq", failedSeq, "predecessorSeq", parentSeq,
                        "beforeHash", failed.contentHash(), "afterHash", predecessor.contentHash(),
                        "targets", targets));
        notifier.notifySkillChanged("platform");
        refreshReceipts(created.seq());
        return store.release(created.seq());
    }

    private boolean failureInProgressBlocked() {
        var release = store.release(store.latestReleaseSeq());
        if (release == null) return false;
        return Set.of("confirmed", "deploying", "pending").contains(release.status())
                && !release.targets().stream().anyMatch(t -> Set.of("mismatch", "active").contains(t.state()));
    }

    public CandidateView createRollbackCandidate(long targetSeq) {
        var active = activeManifest();
        if (active == null) throw conflict("缺少当前生效清单");
        if (!bookkeepingReleaseAllowed()) throw conflict("存在未完成或部分生效发布，不能发起普通回滚");
        var latest = store.release(store.latestReleaseSeq());
        if (latest != null && !"active".equals(latest.status())) throw conflict("当前发布未全部生效");
        var target = store.release(targetSeq);
        if (target == null) throw notFound("历史版本不存在");
        var changes = JSON.createObjectNode().put("rollbackTo", targetSeq);
        return createCandidate(new ChangeRequest(activeReleaseSeq(), changes));
    }

    public List<ReleaseView> releases() {
        var latestSeq = store.latestReleaseSeq();
        if (latestSeq > 0) {
            var latest = store.release(latestSeq);
            if (latest != null && !"active".equals(latest.status())) refreshReceipts(latestSeq);
        }
        return store.releases();
    }

    public ReleaseView release(long seq) {
        var release = store.release(seq);
        if (release == null) throw notFound("发布不存在");
        if (!"active".equals(release.status())) release = refreshReceipts(seq);
        return release;
    }

    // runtime projection endpoint

    public PlatformConfig runtimePlatformConfig() {
        var desired = desiredManifest();
        if (desired == null || !migrationAllowed()) return null;
        // The verified migration snapshot precedes release 1. Never signal a legacy fallback.
        boolean initial = desired.releaseSeq() == 0 && activeReleaseSeq() == 0;
        var release = initial ? null : store.release(desired.releaseSeq());
        if (!initial && release == null) return null;
        var accepted = new ArrayList<String>();
        if (!initial && release.baseHash() != null && !release.baseHash().isBlank()) accepted.add(release.baseHash());
        if (!accepted.contains(desired.contentHash())) accepted.add(desired.contentHash());
        var revoked = new ArrayList<String>();
        var sourceRevisions = new LinkedHashMap<String, Long>();
        for (var source : desired.sources()) sourceRevisions.put(source.id(), source.revision());
        for (var source : desired.chatSources()) sourceRevisions.put(source.id(), source.revision());
        for (var connection : store.connections()) {
            if (connection.revoked()) revoked.add(connection.id());
            if (!sourceRevisions.containsKey(connection.id())) sourceRevisions.put(connection.id(), (long) connection.revision());
        }
        var toolRevisions = new LinkedHashMap<String, Long>();
        for (var skill : desired.skills()) for (var binding : skill.bindings())
            toolRevisions.put(binding.key(), binding.toolRevision());
        return new PlatformConfig(initial ? "initial" : release.releaseId(), desired.releaseSeq(), desired.contentHash(),
                initial || release.parentSeq() == null ? "" : store.release(release.parentSeq()) == null ? ""
                        : store.release(release.parentSeq()).releaseId(),
                accepted, promptForManifest(desired, "business"), promptForManifest(desired, "chat"),
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked, toolRevisions, sourceRevisions);
    }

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
