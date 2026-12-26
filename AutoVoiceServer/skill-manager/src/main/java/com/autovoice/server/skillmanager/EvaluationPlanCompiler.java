package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Validates budgets and freezes the exact case revisions before any worker claims a task. */
record EvaluationPlanCompiler(SkillPlatformStore store, PlatformManifests manifests, EvaluationSuiteStore suites,
                              StudioEvaluationClient evaluations, java.util.function.LongSupplier clock) {
    static final Map<String, JsonNode> CRITICAL = loadMinimum();

    private static Map<String, JsonNode> loadMinimum() {
        try (var in = EvaluationPlanCompiler.class.getResourceAsStream("/studio-regression.json")) {
            var rows = JSON.readTree(Objects.requireNonNull(in));
            var minimum = new HashMap<String, JsonNode>();
            rows.fields().forEachRemaining(e -> minimum.put(e.getKey(), e.getValue()));
            if (minimum.isEmpty()) throw new IllegalStateException("Missing critical regressions");
            return Map.copyOf(minimum);
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, message);
    }

    static String dependencyHash(Candidate candidate) {
        return RuntimeManifest.sha256(canonical(candidate.dependency()));
    }

    // ---------- frozen tasks ----------

    TaskView createTask(TaskRequest request) {
        if (request == null || request.candidateHash() == null || request.candidateHash().isBlank())
            throw bad("缺少候选摘要");
        Candidate candidate = store.candidate(request.candidateHash());
        if (candidate == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "候选不存在");
        String purpose = request.purpose() == null || request.purpose().isBlank() ? "regression" : request.purpose();
        if (!Set.of("regression", "single", "chat", "tool-validation").contains(purpose))
            throw bad("不支持的测试目的 " + purpose);
        if ("chat".equals(purpose)) throw bad("聊天验证使用独立接口");
        RuntimeManifest baseline = manifests.manifestForHash(candidate.baseHash());
        RuntimeManifest candidateManifest = candidate.manifest();
        if (baseline == null) throw missing("缺少冻结基线");
        String dependency = dependencyHash(candidate);
        List<String> modes = request.modes() == null || request.modes().isEmpty()
                ? List.of("replay", "model") : request.modes();
        for (String mode : modes) if (!Set.of("replay", "model", "readonly").contains(mode)) throw bad("未知执行模式 " + mode);
        if (modes.contains("readonly") && !manifests.readOnlyAuthorized()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "真实只读联调未授权");
        }
        if (evaluations == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "评测执行器不可用");
        if (!evaluations.healthy(candidateManifest.buildSha()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "评测执行器不可用或构建不一致");
        int trials = request.modelTrials() == null ? 3 : request.modelTrials();
        if (trials < 1 || trials > 3) throw bad("模型轮次应为 1 到 3");
        if (request.budget() != null && request.budget().maxModelTrials() != null) {
            // Enforce budget before dispatching anything; never silently downgrade to replay.
            int required = estimateModelTrials(purpose, request, modes, trials);
            if (required > request.budget().maxModelTrials())
                throw bad("模型试验预算不足：需要 " + required + " 次，上限 " + request.budget().maxModelTrials());
        }
        if (!manifests.migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停切换");
        long now = clock.getAsLong();
        String taskId = "task-" + UUID.randomUUID();
        String suiteHash;
        ObjectNode plan = JSON.createObjectNode();
        plan.put("purpose", purpose);
        plan.put("baselineHash", candidate.baseHash());
        plan.put("candidateHash", candidate.candidateHash());
        plan.put("dependencyHash", dependency);
        plan.put("frozenAt", now);
        var modeArray = plan.putArray("modes");
        modes.forEach(modeArray::add);
        plan.put("modelTrials", trials);
        var itemArray = plan.putArray("items");
        int itemId = 0;
        if ("single".equals(purpose) || "tool-validation".equals(purpose)) {
            String skillId = request.explicitSkillId();
            SkillRevision revision = null;
            if (skillId == null || skillId.isBlank()) {
                var skillChanges = changesOf(candidate.changes()).stream()
                        .filter(c -> c.path("kind").asText().equals("skill")).findFirst().orElse(null);
                if (skillChanges != null) skillId = skillChanges.path("id").asText();
            }
            if (skillId != null && !skillId.isBlank()) {
                final String wanted = skillId;
                var skill = candidate.manifest().skills().stream().filter(s -> s.id().equals(wanted)).findFirst().orElse(null);
                if (skill != null) revision = store.skill(skill.id(), (int) skill.revision());
            }
            if (revision == null) throw missing("缺少单技能冻结版本");
            suiteHash = "single:" + revision.id() + ":" + revision.revision();
            plan.put("suiteHash", suiteHash);
            plan.put("skillId", revision.id());
            if (revision.examples().isEmpty()) throw bad("单技能验证需要至少一条用例");
            var singleCases = plan.putObject("singleCases");
            plan.putObject("caseVersions");
            var library = store.latestCases();
            for (int i = 0; i < revision.examples().size(); i++) {
                var example = revision.examples().get(i);
                String caseId = "S" + i + "_" + revision.id();
                var frozen = (ObjectNode) singleCase(example, revision, i);
                if (modes.contains("replay")) {
                    var replay = replayFor(library, example.input());
                    for (var field : List.of("clock", "modelTurns", "context", "history", "fixtures"))
                        frozen.set(field, replay.body().path(field));
                    plan.withObject("/caseVersions").put(replay.caseId(), replay.contentHash());
                }
                singleCases.set(caseId, frozen);
                for (String arm : List.of("candidate")) {
                    if (modes.contains("replay")) itemArray.addObject().put("itemId", itemId++)
                            .put("caseId", caseId).put("arm", arm).put("mode", "replay").put("trial", 0);
                    if (modes.contains("model")) for (int t = 0; t < trials; t++)
                        itemArray.addObject().put("itemId", itemId++).put("caseId", caseId)
                                .put("arm", arm).put("mode", "model").put("trial", t);
                    if (modes.contains("readonly")) itemArray.addObject().put("itemId", itemId++)
                            .put("caseId", caseId).put("arm", arm).put("mode", "readonly").put("trial", 0);
                }
            }
        } else {
            if (request.suiteHash() == null || request.suiteHash().isBlank()) throw bad("缺少冻结用例集");
            List<EvaluationSuiteStore.Case> cases;
            try { cases = suites.read(request.suiteHash()); }
            catch (Exception invalidSuite) { throw bad("冻结用例集不存在或无效"); }
            suiteHash = request.suiteHash();
            plan.put("suiteHash", suiteHash);
            plan.put("caseCount", cases.size());
            var versions = plan.putObject("caseVersions");
            Set<String> frozenIds = new HashSet<>();
            cases.forEach(row -> frozenIds.add(row.caseId()));
            for (var row : store.latestCases()) if (frozenIds.contains(row.caseId())) {
                if (row.archived()) throw conflict("用例已归档：" + row.caseId());
                var frozen = cases.stream().filter(c -> c.caseId().equals(row.caseId())).findFirst().orElseThrow();
                if (!frozen.equals(toCase(row.body()))) throw conflict("请按最新用例重新冻结：" + row.caseId());
                versions.put(row.caseId(), row.contentHash());
            }
            for (var row : cases) {
                for (String arm : List.of("baseline", "candidate")) {
                    if (modes.contains("replay")) itemArray.addObject().put("itemId", itemId++)
                            .put("caseId", row.caseId()).put("arm", arm).put("mode", "replay").put("trial", 0);
                    if (modes.contains("model")) for (int t = 0; t < trials; t++)
                        itemArray.addObject().put("itemId", itemId++).put("caseId", row.caseId())
                                .put("arm", arm).put("mode", "model").put("trial", t);
                }
                if (modes.contains("readonly")) itemArray.addObject().put("itemId", itemId++)
                        .put("caseId", row.caseId()).put("arm", "candidate").put("mode", "readonly").put("trial", 0);
            }
        }
        plan.put("itemCount", itemId);
        var counts = plan.putObject("counts");
        counts.put("cases", "single".equals(purpose) || "tool-validation".equals(purpose)
                ? plan.path("singleCases").size() : plan.path("caseCount").asInt(0));
        counts.put("items", itemId);
        boolean diagnostic = Boolean.TRUE.equals(request.diagnostic()) || request.parentTaskId() != null;
        var items = new ArrayList<TaskItemView>();
        for (var item : plan.path("items")) {
            items.add(new TaskItemView(item.path("itemId").asInt(), item.path("caseId").asText(),
                    item.path("arm").asText(), item.path("mode").asText(), item.path("trial").asInt(),
                    "planned", null, null, null, 0));
        }
        var task = new TaskView(taskId, request.parentTaskId(), purpose, candidate.candidateHash(),
                candidate.baseHash(), suiteHash, plan, "queued", diagnostic, now, now, false, items);
        store.saveTask(task);
        return task;
    }

    private int estimateModelTrials(String purpose, TaskRequest request, List<String> modes, int trials) {
        if (!modes.contains("model")) return 0;
        int cases;
        if ("single".equals(purpose) || "tool-validation".equals(purpose)) {
            String skillId = request.explicitSkillId();
            Candidate candidate = store.candidate(request.candidateHash());
            if (candidate != null) {
                if (skillId == null || skillId.isBlank()) {
                    var change = changesOf(candidate.changes()).stream()
                            .filter(c -> c.path("kind").asText().equals("skill")).findFirst().orElse(null);
                    if (change != null) skillId = change.path("id").asText();
                }
                final String id = skillId;
                var skill = candidate.manifest().skills().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
                if (skill != null) {
                    var revision = store.skill(skill.id(), (int) skill.revision());
                    if (revision != null) return revision.examples().size() * trials;
                }
            }
            return 0;
        }
        try {
            cases = suites.read(request.suiteHash()).size();
        } catch (Exception e) { throw bad("用例集不存在"); }
        return cases * 2 * trials;
    }

    static CaseRevision replayFor(List<CaseRevision> library, String input) {
        var matches = library.stream().filter(c -> !c.archived() && input.equals(c.body().path("input").asText())
                && c.body().path("modelTurns").isArray() && !c.body().path("modelTurns").isEmpty()).toList();
        if (matches.size() != 1) throw bad("固定回放需要每条输入在用例库中对应唯一的有效模型回放。请导入或整理样例。");
        return matches.getFirst();
    }

    private JsonNode singleCase(StudioStore.Example example, SkillRevision revision, int index) {
        ObjectNode node = JSON.createObjectNode();
        String caseId = "S" + index + "_" + revision.id();
        node.put("caseId", caseId);
        node.put("input", example.input());
        node.putObject("context");
        node.putArray("history");
        node.put("clock", "2026-12-17T00:00:00Z");
        ArrayNode fixtures = node.putArray("fixtures");
        for (var fixture : example.fixtures() == null ? List.<StudioStore.Fixture>of() : example.fixtures()) {
            String source = revision.bindings().stream().filter(b -> b.toolName().equals(fixture.name()))
                    .map(ToolBinding::sourceId).findFirst().orElse("single");
            ObjectNode f = fixtures.addObject();
            f.put("source", source); f.put("name", fixture.name());
            f.set("arguments", fixture.arguments()); f.set("result", fixture.result());
        }
        node.putArray("modelTurns");
        ObjectNode assertions = node.putObject("assertions");
        assertions.put("group", "target");
        if (example.expected() != null && !example.expected().isBlank())
            assertions.putArray("replyContains").add(example.expected());
        if (example.requiredTool() != null && !example.requiredTool().isBlank()) {
            // Count a follow-up search only when an empty first page precedes a new query.
            long expectedCalls = 1;
            if ("web_search".equals(example.requiredTool()) && fixtures.size() == 2
                    && "web_search".equals(fixtures.get(0).path("name").asText())
                    && "web_search".equals(fixtures.get(1).path("name").asText())
                    && fixtures.at("/0/result/results").isArray() && fixtures.at("/0/result/results").isEmpty()
                    && !fixtures.at("/0/arguments/query").equals(fixtures.at("/1/arguments/query"))) {
                expectedCalls = 2;
            }
            if ("maps_weather".equals(example.requiredTool())) {
                Set<String> cities = new HashSet<>();
                for (var f : fixtures) if ("maps_weather".equals(f.path("name").asText()))
                    cities.add(f.at("/arguments/city").asText());
                expectedCalls = cities.size();
            }
            assertions.putObject("calls").put(example.requiredTool(), Math.max(1, expectedCalls));
        }
        if (example.forbiddenTool() != null && !example.forbiddenTool().isBlank())
            assertions.putArray("forbiddenTools").add(example.forbiddenTool());
        if (assertions.size() < 2) assertions.put("intent", "none");
        return node;
    }

    static List<JsonNode> changesOf(JsonNode changes) {
        var out = new ArrayList<JsonNode>();
        if (changes == null || !changes.isObject()) return out;
        for (var item : changes.path("skills")) {
            ObjectNode node = item.isObject() ? ((ObjectNode) item).deepCopy() : JSON.createObjectNode().put("id", item.asText());
            node.put("kind", "skill"); if (!node.has("action")) node.put("action", "update");
            out.add(node);
        }
        for (var item : changes.path("prompts")) {
            ObjectNode node = JSON.createObjectNode().put("kind", "prompt")
                    .put("id", item.isObject() ? item.path("id").asText() : item.asText());
            out.add(node);
        }
        for (var item : changes.path("connections")) {
            ObjectNode node = JSON.createObjectNode().put("kind", "connection")
                    .put("id", item.isObject() ? item.path("id").asText() : item.asText());
            out.add(node);
        }
        for (var item : changes.path("tools")) {
            ObjectNode node = item.isObject() ? ((ObjectNode) item).deepCopy() : JSON.createObjectNode();
            node.put("kind", "tool");
            out.add(node);
        }
        return out;
    }

    static EvaluationSuiteStore.Case toCase(JsonNode node) {
        if (node == null) return null;
        return new EvaluationSuiteStore.Case(node.path("caseId").asText(), node.path("input").asText(),
                node.path("context"), node.path("history"), node.path("clock").asText(), node.path("modelTurns"),
                node.path("fixtures"), node.path("assertions"));
    }
}
