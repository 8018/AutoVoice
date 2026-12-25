package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.SkillPlatformService.BUILTIN_SKILLS;
import static com.autovoice.server.skillmanager.SkillPlatformService.RESERVED_TOOL_NAMES;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Workspace read views, skill revision/lifecycle operations, connections/tools, and prompt drafts.
 */
final class SkillPlatformCatalogService {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

    private final SkillPlatformService facade;
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillWebhookNotifier notifier;

    SkillPlatformCatalogService(SkillPlatformService facade, SqliteSkillStore legacy,
                                SkillPlatformStore store, SkillWebhookNotifier notifier) {
        this.facade = facade;
        this.legacy = legacy;
        this.store = store;
        this.notifier = notifier;
    }

    WorkspaceView workspace() {
        // The manager may start before the first gateway publishes its build.
        if (facade.activeReleaseSeq() == 0 && store.latestReleaseSeq() == 0) facade.alignInitialBaselineBuild();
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
        } else {
            migrationMap.put("switchAllowed", false);
        }
        var active = facade.activeManifest();
        var desired = facade.desiredManifest();
        var releases = store.releases();
        var latestRelease = releases.isEmpty() ? null : releases.getFirst();
        var skills = new ArrayList<Map<String, Object>>();
        for (var builtin : builtinSkills()) skills.add(builtin);
        var activeSkills = active == null ? Map.<String, RuntimeManifest.Skill>of() : active.skills().stream()
                .collect(Collectors.toMap(RuntimeManifest.Skill::id, s -> s, (a, b) -> a));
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
        for (var c : store.candidates()) candidateViews.add(facade.candidateView(c));
        var releaseSummaries = new ArrayList<Map<String, Object>>();
        for (var r : releases) {
            var node = new LinkedHashMap<String, Object>();
            node.put("seq", r.seq());
            node.put("releaseId", r.releaseId());
            node.put("parentSeq", r.parentSeq());
            node.put("baseHash", r.baseHash());
            node.put("candidateHash", r.candidateHash());
            node.put("contentHash", r.contentHash());
            node.put("status", r.status());
            node.put("rollbackTargetSeq", r.rollbackTargetSeq());
            node.put("reason", r.reason());
            node.put("actor", r.actor());
            node.put("createdAt", r.createdAt());
            node.put("confirmedAt", r.confirmedAt());
            node.put("activatedAt", r.activatedAt());
            node.put("targets", r.targets());
            node.put("eventCount", r.events().size());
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
        return new WorkspaceView(workspaceSnapshot(), migrationMap, facade.activeReleaseSeq(),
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
        for (var skill : store.latestSkills()) {
            skills.add(Map.of("id", skill.id(), "revision", skill.revision(), "hash", skill.contentHash()));
        }
        state.put("skills", skills);
        var connections = new ArrayList<Object>();
        for (var connection : store.connections()) {
            connections.add(Map.of("id", connection.id(), "revision", connection.revision(),
                    "digest", connection.credentialVersion()));
        }
        state.put("connections", connections);
        var tools = new ArrayList<Object>();
        for (var tool : store.latestTools()) {
            tools.add(Map.of("connection", tool.connectionId(), "name", tool.name(),
                    "revision", tool.revision(), "hash", tool.contentHash()));
        }
        state.put("tools", tools);
        for (String scope : List.of("business", "chat")) {
            var candidate = store.promptCandidate(scope);
            state.put("prompt_" + scope, candidate == null ? "" : candidate.baseRevision() + ":" + candidate.value());
        }
        return RuntimeManifest.sha256(canonical(state));
    }

    List<SkillSummary> skillsForApi() {
        var active = facade.activeManifest();
        var activeSkills = active == null ? Map.<String, RuntimeManifest.Skill>of() : active.skills().stream()
                .collect(Collectors.toMap(RuntimeManifest.Skill::id, s -> s, (a, b) -> a));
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

    SkillDetail skillDetail(String id) {
        if (BUILTIN_SKILLS.contains(id)) {
            var summary = new SkillSummary(id, 1, "system", id, "代码内置能力", "", List.of(), true,
                    List.of(), "llm", "readonly");
            return new SkillDetail(summary, List.of(), null, List.of(), Map.of(), Map.of());
        }
        var latest = store.latestSkill(id);
        if (latest == null) throw SkillPlatformService.notFound("技能不存在");
        var active = facade.activeManifest();
        RuntimeManifest.Skill activeSkill = active == null ? null : active.skills().stream()
                .filter(s -> s.id().equals(id)).findFirst().orElse(null);
        SkillRevision activeRevision = null;
        for (var route : active == null ? List.<RuntimeManifest.SkillRoute>of() : active.routes()) {
            if (route.skillId().equals(id)) {
                var revision = store.skill(id, (int) route.skillRevision());
                if (revision != null) activeRevision = revision;
                if (activeSkill == null) {
                    activeSkill = active.skills().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
                }
            }
        }
        if (activeRevision == null && activeSkill != null) {
            activeRevision = store.skill(id, (int) activeSkill.revision());
        }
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
                lastRun.put("status", facade.candidateView(candidate).readiness().ready()
                        ? "ready_to_confirm" : "pending_test");
                lastRun.put("createdAt", candidate.createdAt());
                break;
            }
        }
        return new SkillDetail(summary, store.skillRevisions(id), activeRevision, impacts, tests, lastRun);
    }

    ConnectionView connectionView(ConnectionRevision connection) {
        var referencedBy = new ArrayList<String>();
        var affected = new ArrayList<String>();
        for (var skill : store.latestSkills()) {
            boolean uses = skill.bindings().stream().anyMatch(b -> b.sourceId().equals(connection.id()));
            if (uses) {
                referencedBy.add(skill.id());
                if (!skill.effectiveRange().equals(connection.scope()) && !"chat".equals(skill.effectiveRange())) {
                    affected.add(skill.id());
                }
            }
        }
        return new ConnectionView(connection.id(), connection.revision(), connection.name(), connection.description(),
                connection.scope(), connection.mcpUrl(), connection.authHeader(),
                connection.authValue().isBlank() ? "" : "****", connection.toolsJson(), connection.enabled(),
                connection.capabilities(), connection.revoked(), connection.credentialVersion(),
                List.copyOf(referencedBy), List.copyOf(affected));
    }

    List<ConnectionView> connections() {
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

    List<ToolView> toolViews() {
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

    List<ToolRevision> toolRevisions(String connectionId, String name) {
        if (DeviceActionCatalog.isVehicleSource(connectionId)) {
            return DeviceActionCatalog.find(connectionId, name)
                    .map(fn -> List.of(SkillManifestCompiler.toDeviceActionToolRevision(fn)))
                    .orElse(List.of());
        }
        return store.allToolRevisions(connectionId, name);
    }

    List<Map<String, Object>> connectionImpact(String id) {
        var connection = store.connection(id);
        if (connection == null) throw SkillPlatformService.notFound("连接不存在");
        var list = new ArrayList<Map<String, Object>>();
        for (var skill : store.latestSkills()) {
            var tools = skill.bindings().stream().filter(b -> b.sourceId().equals(id))
                    .map(ToolBinding::toolName).toList();
            if (!tools.isEmpty()) {
                var impact = new LinkedHashMap<String, Object>();
                impact.put("skillId", skill.id());
                impact.put("range", skill.effectiveRange());
                impact.put("revision", skill.revision());
                impact.put("tools", tools);
                impact.put("active", facade.activeManifest() != null && facade.activeManifest().routes().stream()
                        .anyMatch(r -> r.skillId().equals(skill.id())));
                impact.put("action", "先建立候选");
                list.add(impact);
            }
        }
        return list;
    }

    // ---------- skill revisions / lifecycle ----------

    SkillDetail saveSkill(SkillInput input) {
        if (input == null || input.id() == null) throw SkillPlatformService.bad("缺少技能 ID");
        String id = input.id();
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        }
        if (!ID.matcher(id).matches()) throw SkillPlatformService.bad("技能 ID 无效");
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停写入与切换");
        var latest = store.latestSkill(id);
        int expected = latest == null ? 0 : latest.revision();
        if (input.baseRevision() != null && input.baseRevision() != expected) {
            throw SkillPlatformService.conflict("草稿版本已变化，请重读工作区");
        }
        if (latest != null && input.baseRevision() == null) throw SkillPlatformService.conflict("缺少基础版本");
        if (input.name() == null || input.name().isBlank() || input.instructions() == null
                || input.instructions().isBlank()) {
            throw SkillPlatformService.bad("技能名称和指令不能为空");
        }
        String range = input.range() == null ? "" : input.range().strip().toLowerCase();
        if (range.length() > 32) throw SkillPlatformService.bad("范围过长");
        var bindings = new ArrayList<ToolBinding>();
        var seen = new HashSet<String>();
        for (var binding : input.bindings() == null ? List.<ToolBinding>of() : input.bindings()) {
            if (binding == null || binding.sourceId() == null || binding.toolName() == null
                    || binding.sourceId().isBlank() || binding.toolName().isBlank()) {
                throw SkillPlatformService.bad("工具绑定无效");
            }
            if (RESERVED_TOOL_NAMES.contains(binding.toolName())
                    && !(DeviceActionCatalog.isVehicleSource(binding.sourceId())
                        && DeviceActionCatalog.find(binding.sourceId(), binding.toolName()).isPresent())) {
                throw SkillPlatformService.bad("保留工具不可绑定");
            }
            if (latest != null && !latest.bindingIssues().isEmpty() && binding.toolRevision() <= 0) {
                throw SkillPlatformService.bad("请明确选择工具修订以重新绑定");
            }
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
            if (tool == null) {
                throw SkillPlatformService.bad("工具不存在或修订无效 " + binding.sourceId() + "/" + binding.toolName());
            }
            if (!seen.add(binding.sourceId() + "/" + binding.toolName())) {
                throw SkillPlatformService.bad("重复绑定工具 " + binding.toolName());
            }
            bindings.add(new ToolBinding(binding.sourceId(), binding.toolName(), tool.revision()));
        }
        var examples = input.examples() == null ? List.<StudioStore.Example>of() : input.examples();
        validateExamples(examples);
        var body = new SkillRevision(id, expected + 1, range, input.name().trim(),
                input.description() == null ? "" : input.description(), input.instructions(), bindings,
                false, examples, "chat".equals(range) ? "chat" : "llm", List.of(),
                "chat".equals(range) ? null : input.routing());
        if (canonical(body).getBytes(StandardCharsets.UTF_8).length > 512_000) {
            throw SkillPlatformService.bad("技能内容过大");
        }
        store.appendSkillRevision(body);
        if (store.skillStatus(id) == null) store.setSkillStatus(id, "draft");
        return skillDetail(id);
    }

    private static void validateExamples(List<StudioStore.Example> examples) {
        for (var e : examples) {
            if (e == null || e.input() == null || e.input().isBlank() || e.fixtures() == null || e.expected() == null
                    || e.requiredTool() == null || e.forbiddenTool() == null
                    || (!e.requiredTool().isBlank() && e.requiredTool().equals(e.forbiddenTool()))) {
                throw SkillPlatformService.bad("示例格式无效");
            }
            for (var f : e.fixtures()) {
                if (f == null || f.name() == null || f.name().isBlank() || f.arguments() == null
                        || !f.arguments().isObject() || f.result() == null) {
                    throw SkillPlatformService.bad("示例固定数据无效");
                }
            }
        }
    }

    SkillSummary duplicateSkill(String sourceId, String newId) {
        if (sourceId == null || BUILTIN_SKILLS.contains(sourceId) || sourceId.startsWith("builtin:")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        }
        if (newId == null || !ID.matcher(newId).matches()) throw SkillPlatformService.bad("新技能 ID 无效");
        if (BUILTIN_SKILLS.contains(newId) || newId.startsWith("builtin:")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        }
        if (store.latestSkill(newId) != null) throw SkillPlatformService.conflict("技能 ID 已存在");
        var source = store.latestSkill(sourceId);
        if (source == null) throw SkillPlatformService.notFound("技能不存在");
        if (!source.bindingIssues().isEmpty()) throw SkillPlatformService.conflict("请先重新绑定失效工具");
        var copy = new SkillRevision(newId, 1, source.range(), source.name(), source.description(),
                source.instructions(), source.bindings(), false, source.examples(), source.scope(),
                List.of(), source.routing());
        store.appendSkillRevision(copy);
        store.setSkillStatus(newId, "draft");
        return skillsForApi().stream().filter(s -> s.id().equals(newId)).findFirst().orElseThrow();
    }

    SkillImpact impactFor(String id, String action) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:")) {
            return new SkillImpact(id, "system", 1, List.of(), true, "builtin_readonly");
        }
        var latest = store.latestSkill(id);
        if (latest == null) throw SkillPlatformService.notFound("技能不存在");
        var active = facade.activeManifest();
        boolean activeRoute = active != null && active.routes().stream().anyMatch(r -> r.skillId().equals(id));
        boolean published = store.releases().stream()
                .anyMatch(r -> r.manifestJson().contains("\"id\":\"" + id + "\""));
        var tools = latest.bindings().stream().map(ToolBinding::toolName).toList();
        String range = latest.effectiveRange();
        boolean blocked = false;
        String reason = "";
        if ("restore".equals(action)) {
            if (!latest.bindingIssues().isEmpty()) {
                blocked = true;
                reason = latest.bindingIssues().getFirst().kind();
            } else if (!SkillRouter.isSupportedRange(range) && !"chat".equals(range)) {
                blocked = true;
                reason = "unsupported_range";
            } else if (active != null && active.routes().stream().anyMatch(r -> r.range().equals(range)
                    && !r.skillId().equals(id))) {
                blocked = true;
                reason = "range_occupied";
            } else {
                for (var b : latest.bindings()) {
                    if (DeviceActionCatalog.isVehicleSource(b.sourceId())) {
                        if (b.toolRevision() != 1
                                || DeviceActionCatalog.find(b.sourceId(), b.toolName()).isEmpty()) {
                            blocked = true;
                            reason = "tool_unavailable:" + b.key();
                            break;
                        }
                        continue;
                    }
                    var tool = store.tool(b.sourceId(), b.toolName(), (int) b.toolRevision());
                    var connection = store.connection(b.sourceId());
                    if (tool == null || !tool.readOnly() || !"active".equals(tool.status())) {
                        blocked = true;
                        reason = "tool_unavailable:" + b.key();
                        break;
                    }
                    if (connection == null || connection.revoked() || !connection.enabled()
                            || connection.mcpUrl().isBlank()) {
                        blocked = true;
                        reason = "endpoint_or_credential_unavailable:" + b.sourceId();
                        break;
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

    LifecycleResult changeLifecycle(String id, String action, Boolean confirmed, String actor, String sessionId) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        }
        String normalized = action == null ? "" : action.strip().toLowerCase();
        if (!Set.of("disable", "restore", "delete").contains(normalized)) {
            throw SkillPlatformService.bad("未知生命周期操作");
        }
        if (store.latestSkill(id) == null) throw SkillPlatformService.notFound("技能不存在");
        var impact = impactFor(id, normalized);
        if (impact.blocked()) throw SkillPlatformService.conflict("不能" + normalized + "：" + impact.reason());
        if (!Boolean.TRUE.equals(confirmed)) {
            return new LifecycleResult(id, normalized, "confirmation_required", impact, null, null);
        }
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停切换");
        if (!facade.bookkeepingReleaseAllowed()) throw SkillPlatformService.conflict("存在未完成或部分生效发布，请先处理");
        var active = facade.activeManifest();
        if (active == null) throw SkillPlatformService.conflict("缺少当前生效清单");
        ObjectNode changes = JSON.createObjectNode();
        changes.putArray("skills").addObject().put("id", id).put("action", normalized);
        var candidate = facade.createCandidate(new ChangeRequest(facade.activeReleaseSeq(), changes)).candidate();
        if (!candidate.blockers().isEmpty()) {
            throw SkillPlatformService.conflict("生命周期影响检查未通过：" + String.join("; ", candidate.blockers()));
        }
        return new LifecycleResult(id, normalized, "pending_test", impact, null, candidate.candidateHash());
    }

    void deleteRevision(String id, int revision) {
        if (BUILTIN_SKILLS.contains(id) || id.startsWith("builtin:")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "代码内置技能只读");
        }
        var target = store.skill(id, revision);
        if (target == null) throw SkillPlatformService.notFound("技能修订不存在");
        boolean referenced = false;
        for (var release : store.releases()) {
            if (release.manifestJson().contains("\"id\":\"" + id + "\"")
                    && (release.manifestJson().contains("\"revision\":" + revision + ",")
                        || release.manifestJson().contains("\"revision\":" + revision + "}"))) {
                referenced = true;
            }
        }
        var active = facade.activeManifest();
        if (active != null && active.skills().stream().anyMatch(s -> s.id().equals(id) && s.revision() == revision)) {
            referenced = true;
        }
        if (store.tasks().stream().anyMatch(t -> t.plan().path("skillId").asText("").equals(id))) {
            referenced = true;
        }
        var taskCandidates = new HashSet<String>();
        for (var task : store.tasks()) if (task.candidateHash() != null) taskCandidates.add(task.candidateHash());
        for (var candidate : store.candidates()) {
            if (!taskCandidates.contains(candidate.candidateHash())) continue;
            if (candidate.manifest().skills().stream().anyMatch(s -> s.id().equals(id) && s.revision() == revision)) {
                referenced = true;
            }
        }
        if (referenced) throw SkillPlatformService.conflict("该修订被发布、任务或回滚引用，不能物理删除");
        try (var c = legacy.connect(); var q = c.prepareStatement(
                "DELETE FROM platform_skills WHERE id=? AND revision=?")) {
            q.setString(1, id);
            q.setInt(2, revision);
            if (q.executeUpdate() != 1) throw SkillPlatformService.notFound("技能修订不存在");
        } catch (SQLException e) {
            throw new IllegalStateException("revision delete failed", e);
        }
    }

    // ---------- connections / tools ----------

    ConnectionView saveConnection(ConnectionInput input) {
        if (input == null || input.id() == null || !ID.matcher(input.id()).matches()) {
            throw SkillPlatformService.bad("连接 ID 无效");
        }
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停写入与切换");
        var existing = store.connection(input.id());
        int expected = existing == null ? 0 : existing.revision();
        if (input.baseRevision() != null && input.baseRevision() != expected) {
            throw SkillPlatformService.conflict("连接版本已变化，请重读工作区");
        }
        if (existing != null && input.baseRevision() == null) throw SkillPlatformService.conflict("缺少基础版本");
        String scope;
        if (input.scope() == null || input.scope().isBlank()) scope = existing == null ? "llm" : existing.scope();
        else if ("llm".equals(input.scope()) || "chat".equals(input.scope())) scope = input.scope();
        else scope = null;
        if (scope == null) throw SkillPlatformService.bad("不支持的模型域");
        String authValue = input.authValue() == null || input.authValue().isBlank()
                ? (existing == null ? "" : existing.authValue()) : input.authValue();
        String toolsJson = input.toolsJson() == null ? (existing == null ? "[]" : existing.toolsJson()) : input.toolsJson();
        try {
            var parsed = JSON.readTree(toolsJson);
            if (!parsed.isArray()) throw SkillPlatformService.bad("工具清单格式无效");
        } catch (IOException e) {
            throw SkillPlatformService.bad("工具清单格式无效");
        }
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
        if (existing != null && existing.revoked()) throw SkillPlatformService.conflict("已撤销凭据的连接不能通过编辑恢复");
        store.appendConnectionRevision(body);
        return connectionView(store.connection(input.id()));
    }

    ImportResult importTools(String connectionId, List<ToolInfo> discovered) {
        var connection = store.connection(connectionId);
        if (connection == null) throw SkillPlatformService.notFound("连接不存在");
        if (discovered == null || discovered.isEmpty()) throw SkillPlatformService.bad("未发现可用工具");
        Map<String, JsonNode> selection = new HashMap<>();
        try {
            var arr = JSON.readTree(connection.toolsJson());
            if (arr.isArray()) {
                for (var item : arr) {
                    if (item.path("name").isTextual()) selection.put(item.path("name").asText(), item);
                }
            }
        } catch (IOException ignored) {}
        boolean explicit = !selection.isEmpty();
        var resultTools = new ArrayList<Map<String, Object>>();
        int added = 0;
        var affected = new LinkedHashSet<String>();
        for (var info : discovered) {
            if (info == null || info.name() == null || info.name().isBlank()) continue;
            if (RESERVED_TOOL_NAMES.contains(info.name())) {
                throw SkillPlatformService.bad("工具名与保留工具冲突 " + info.name());
            }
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
                        && b.toolName().equals(info.name()) && (before == null || b.toolRevision() != saved.revision()))) {
                    affected.add(skill.id());
                }
            }
            var node = new LinkedHashMap<String, Object>();
            node.put("name", saved.name());
            node.put("revision", saved.revision());
            node.put("description", saved.description());
            node.put("readOnly", saved.readOnly());
            node.put("affected", isNew);
            resultTools.add(node);
        }
        return new ImportResult(connectionId, connection.revision(), resultTools.size(), added,
                resultTools, List.copyOf(affected),
                added == 0 ? "工具无变化" : "已生成新的工具修订；请在候选中核对受影响技能");
    }

    ConnectionView revokeCredential(String connectionId, String actor, String sessionId) {
        var connection = store.connection(connectionId);
        if (connection == null) throw SkillPlatformService.notFound("连接不存在");
        var revoked = store.setConnectionRevoked(connectionId, true);
        store.addReleaseEvent(null, "credential_revoked", actor, SkillPlatformService.safeSession(sessionId), "",
                Map.of("connectionId", connectionId, "credentialVersion", revoked.credentialVersion()));
        try { facade.projectConnections(); } catch (RuntimeException ignored) {}
        notifier.notifySkillChanged("platform");
        return connectionView(revoked);
    }

    // ---------- prompts ----------

    PromptState savePrompt(String scope, String value, Integer baseRevision, String actor) {
        if (!Set.of("business", "chat").contains(scope)) throw SkillPlatformService.bad("未知提示词范围");
        if (value == null) throw SkillPlatformService.bad("缺少提示词内容");
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停写入与切换");
        int latest = latestPromptRevision(scope);
        if (baseRevision != null && baseRevision != latest) {
            throw SkillPlatformService.conflict("提示词版本已变化，请重读工作区");
        }
        if (store.promptRevisions(scope).isEmpty()) store.appendPromptRevision(scope, "", "migration", true);
        store.appendPromptRevision(scope, value, actor, false);
        int base = facade.activePromptRevision(scope) > 0 ? facade.activePromptRevision(scope) : Math.max(1, latest);
        store.savePromptCandidate(scope, base, value);
        return promptState(scope);
    }

    int latestPromptRevision(String scope) {
        var revisions = store.promptRevisions(scope);
        return revisions.isEmpty() ? 0 : ((Number) revisions.getLast().get("revision")).intValue();
    }

    PromptState promptState(String scope) {
        if (!Set.of("business", "chat").contains(scope)) throw SkillPlatformService.bad("未知提示词范围");
        int activeRev = facade.activePromptRevision(scope);
        if (activeRev == 0 && store.promptRevisions(scope).isEmpty()) {
            store.appendPromptRevision(scope, "", "migration", true);
            activeRev = 1;
        }
        if (activeRev == 0) activeRev = latestPromptRevision(scope);
        String activeValue = store.promptValue(scope, activeRev);
        if (activeValue == null) activeValue = store.setting("platform_" + scope + "_prompt_raw", "");
        String effective = store.setting("platform_" + scope + "_prompt", "");
        if (effective.isBlank()) {
            effective = "chat".equals(scope)
                    ? SkillManifestCompiler.CHAT_DEFAULT : SkillManifestCompiler.BUSINESS_DEFAULT;
        }
        return new PromptState(scope, activeRev == 0 ? null : activeRev, activeValue, effective,
                RuntimeManifest.sha256(effective), latestPromptRevision(scope),
                store.promptCandidate(scope), store.promptRevisions(scope));
    }
}
