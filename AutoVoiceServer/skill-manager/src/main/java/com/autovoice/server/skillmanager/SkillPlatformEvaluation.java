package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.autovoice.server.skillmcp.SkillRoutingPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Frozen evaluation plans, recoverable tasks, evidence gate and release readiness. */
final class SkillPlatformEvaluation {
    static final Map<String, JsonNode> CRITICAL = loadMinimum();
    private static final Set<String> RESERVED = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            "mcp_tools_get", "mcp_tools_execute");

    private static Map<String, JsonNode> loadMinimum() {
        try (var in = SkillPlatformEvaluation.class.getResourceAsStream("/studio-regression.json")) {
            var rows = JSON.readTree(Objects.requireNonNull(in));
            var minimum = new HashMap<String, JsonNode>();
            rows.fields().forEachRemaining(e -> minimum.put(e.getKey(), e.getValue()));
            if (minimum.isEmpty()) throw new IllegalStateException("Missing critical regressions");
            return Map.copyOf(minimum);
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }

    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final EvaluationSuiteStore suites;
    private final SkillPlatformService service;
    private final StudioEvaluationClient evaluations;
    private final RuntimeManifestClient runtime;
    private final java.util.function.LongSupplier clock;
    private final ExecutorService worker;
    private final Map<String, Future<?>> running = new ConcurrentHashMap<>();

    SkillPlatformEvaluation(SqliteSkillStore legacy, SkillPlatformStore store, SkillPlatformService service,
                            StudioEvaluationClient evaluations, RuntimeManifestClient runtime,
                            java.util.function.LongSupplier clock) {
        this.legacy = legacy;
        this.store = store;
        this.suites = new EvaluationSuiteStore(legacy);
        this.service = service;
        this.evaluations = evaluations;
        this.runtime = runtime;
        this.clock = clock;
        this.worker = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "skill-platform-eval");
            t.setDaemon(true);
            return t;
        });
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

    String dependencyHash(Candidate candidate) {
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
        RuntimeManifest baseline = service.manifestForHash(candidate.baseHash());
        RuntimeManifest candidateManifest = candidate.manifest();
        if (baseline == null) throw missing("缺少冻结基线");
        String dependency = dependencyHash(candidate);
        List<String> modes = request.modes() == null || request.modes().isEmpty()
                ? List.of("replay", "model") : request.modes();
        for (String mode : modes) if (!Set.of("replay", "model", "readonly").contains(mode)) throw bad("未知执行模式 " + mode);
        if (modes.contains("readonly") && !service.readOnlyAuthorized()) {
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
        if (!service.migrationAllowed()) throw conflict("迁移存在未解决冲突，已暂停切换");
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

    private boolean versionsCurrent(TaskView batch) {
        var versions = batch.plan().path("caseVersions");
        if (!versions.isObject()) return false;
        Map<String,String> current = new HashMap<>();
        for (var row : store.latestCases()) if (!row.archived()) current.put(row.caseId(), row.contentHash());
        for (var it = versions.fields(); it.hasNext();) {
            var entry = it.next();
            if (!entry.getValue().asText().equals(current.get(entry.getKey()))) return false;
        }
        return true;
    }

    private static CaseRevision replayFor(List<CaseRevision> library, String input) {
        var matches = library.stream().filter(c -> !c.archived() && input.equals(c.body().path("input").asText())
                && c.body().path("modelTurns").isArray() && !c.body().path("modelTurns").isEmpty()).toList();
        if (matches.size() != 1) throw bad("固定回放需要每条输入在用例库中对应唯一的有效模型回放。请导入或整理样例。");
        return matches.getFirst();
    }

    // Diagnostic execution uses only the saved revision and recorded model/tool responses.
    // It never creates a candidate or writes evidence that could qualify a release.
    StudioRunner.Result trial(String id, int revision, String input) {
        var skill = store.latestSkill(id);
        if (skill == null || skill.revision() != revision) throw conflict("草稿已变化，请重新加载后试跑");
        if (input == null || input.isBlank()) throw bad("请输入试跑话术");
        var frozen = toCase(replayFor(store.latestCases(), input.strip()).body());
        var preview = service.compileTrial(skill);
        if (!preview.blockers().isEmpty()) throw conflict("草稿存在未解决的绑定或范围冲突");
        if (evaluations == null || !evaluations.healthy(preview.manifest().buildSha()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "隔离评测器不可用");
        long start = System.nanoTime();
        var actual = evaluations.execute(UUID.randomUUID().toString(), "candidate", preview.manifest(),
                preview.businessPrompt(), frozen, "replay", 0);
        var grade = StudioRunner.grade(frozen, actual, preview.manifest().contentHash());
        var events = new ArrayList<StudioRunner.Event>();
        if (actual.events() != null) for (var event : actual.events()) if (event != null)
            events.add(new StudioRunner.Event(StudioEvidence.mask(event.kind()), event.round(), StudioEvidence.copy(event)));
        var errors = new ArrayList<>(grade.errors());
        if (actual.reasons() != null) errors.addAll(actual.reasons());
        String status = !grade.complete() ? "证据不完整" : errors.isEmpty() ? "通过" : "失败";
        String reply = actual.reply() == null ? "" : actual.reply().path("text").asText("");
        return new StudioRunner.Result(events, StudioEvidence.mask(reply), status,
                errors.stream().filter(Objects::nonNull).map(StudioEvidence::mask).toList(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), List.of());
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

    private final Set<String> executing = ConcurrentHashMap.newKeySet();

    public TaskView runTaskNow(String taskId) {
        if (!executing.add(taskId)) return store.task(taskId);
        try { return executeClaimed(taskId); }
        finally { executing.remove(taskId); }
    }

    // A first-time range cannot legally replay the candidate's tool calls. The suite
    // freezes a separate response for that arm. Existing routes retain identical tests.
    static boolean newlyRouted(EvaluationSuiteStore.Case row, RuntimeManifest baseline, RuntimeManifest candidate) {
        var matchers = SkillRoutingPolicy.fromManifest(candidate.skills(), candidate.routes());
        var decision = SkillRoutingPolicy.route(row.input(), SkillRouter.Context.EMPTY, matchers);
        return decision.business() && row.history().isEmpty() && !StudioNavigationEvidence.requested(row)
                && baseline.routes().stream().noneMatch(route -> route.range().equals(decision.range()))
                && candidate.routes().stream().anyMatch(route -> route.range().equals(decision.range()));
    }

    static EvaluationSuiteStore.Case unavailableBaseline(EvaluationSuiteStore.Case row) {
        var assertions = JSON.createObjectNode().put("group", row.group()).put("intent", "none").put("noTools", true);
        assertions.putArray("replyContains").add(SkillRequestAssembler.UNAVAILABLE);
        assertions.set("forbiddenTools", row.assertions().path("forbiddenTools").isArray()
                ? row.assertions().get("forbiddenTools") : JSON.createArrayNode());
        ObjectNode context = row.context().deepCopy();
        JsonNode turns = context.remove("unavailableModelTurns");
        return new EvaluationSuiteStore.Case(row.caseId(), row.input(), context, row.history(), row.clock(),
                turns == null ? JSON.createArrayNode() : turns, JSON.createArrayNode(), assertions);
    }

    private TaskView executeClaimed(String taskId) {
        TaskView task = store.task(taskId);
        if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        if (task.cancelled() || !Set.of("queued", "running").contains(task.status())) return task;
        Candidate candidate = store.candidate(task.candidateHash());
        if (candidate == null) throw missing("缺少候选");
        RuntimeManifest baseline = service.manifestForHash(candidate.baseHash());
        RuntimeManifest candidateManifest = candidate.manifest();
        if (baseline == null) throw missing("缺少冻结基线");
        String dependency = task.plan().path("dependencyHash").asText(dependencyHash(candidate));
        if (!dependency.equals(dependencyHash(candidate))) throw conflict("候选依赖已变化");
        store.updateTaskStatus(taskId, "running", false);
        Map<String, JsonNode> singleCases = new LinkedHashMap<>();
        if (task.plan().has("singleCases")) {
            task.plan().path("singleCases").fields().forEachRemaining(e -> singleCases.put(e.getKey(), e.getValue()));
        }
        Map<String, EvaluationSuiteStore.Case> suiteCases = new LinkedHashMap<>();
        if (!task.suiteHash().startsWith("single:")) {
            try {
                for (var row : suites.read(task.suiteHash())) suiteCases.put(row.caseId(), row);
            } catch (Exception e) { throw missing("缺少冻结用例集"); }
        }
        boolean cancelled = false;
        for (var item : task.items()) {
            TaskView current = store.task(taskId);
            if (current == null || current.cancelled()) { cancelled = true; break; }
            if (!"planned".equals(item.status()) && !"queued".equals(item.status())) continue;
            if (!store.claimTaskItem(taskId, item.itemId())) continue;
            EvaluationSuiteStore.Case test = "single".equals(task.purpose()) || "tool-validation".equals(task.purpose())
                    ? toCase(singleCases.get(item.caseId())) : suiteCases.get(item.caseId());
            if (test == null) {
                store.updateTaskItem(taskId, item.itemId(), "failed", null, "缺少冻结用例", null, item.attempts() + 1);
                continue;
            }
            boolean armBaseline = "baseline".equals(item.arm());
            var manifest = armBaseline ? baseline : candidateManifest;
            String prompt = service.promptForManifest(manifest, "business");
            long start = System.nanoTime();
            boolean unavailable = armBaseline && "regression".equals(task.purpose())
                    && newlyRouted(test, baseline, candidateManifest);
            if (unavailable) test = unavailableBaseline(test);
            var actual = evaluations.execute(UUID.randomUUID().toString(), armBaseline ? "baseline" : "candidate",
                    manifest, prompt, test, item.mode(), item.trial());
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            var grade = StudioRunner.grade(test, actual, manifest.contentHash());
            if (unavailable && grade.complete() && (!SkillRequestAssembler.UNAVAILABLE.equals(actual.reply().path("text").asText())
                    || actual.events().stream().filter(ev -> "model".equals(ev.kind()))
                    .anyMatch(ev -> !ev.data().path("tools").isArray() || !ev.data().path("tools").isEmpty()))) {
                grade = new StudioRunner.Grade(true, List.of("旧版须明确说明能力不可用，且不得暴露工具"), false);
            }
            String status = "timeout".equals(actual.status()) ? "超时" : !grade.complete() ? "运行异常"
                    : grade.errors().isEmpty() ? "通过" : "失败";
            ObjectNode metadata = JSON.createObjectNode();
            metadata.put("runId", UUID.randomUUID().toString()).put("caseId", test.caseId())
                    .put("suiteHash", task.suiteHash()).put("variant", armBaseline ? "baseline" : "candidate")
                    .put("executionMode", item.mode()).put("trial", item.trial())
                    .put("taskId", taskId).put("batchId", taskId).put("parentTaskId", task.parentTaskId() == null ? "" : task.parentTaskId())
                    .put("dependencyHash", dependency)
                    .put("baselineHash", candidate.baseHash()).put("candidateHash", candidate.candidateHash())
                    .put("contentHash", actual.contentHash()).put("buildSha", manifest.buildSha())
                    .put("snapshotVersion", manifest.snapshotVersion()).put("status", actual.status())
                    .put("device", "未采集");
            metadata.put("model", actual.requestHashes() != null && !actual.requestHashes().isEmpty() ? "已采集" : "未采集");
            metadata.put("protocol", !StudioNavigationEvidence.requested(test) ? "未采集"
                    : grade.complete() ? "已核验" : "证据不足");
            metadata.put("onlyMissingPositive", grade.onlyMissingPositive());
            metadata.put("unavailableBaseline", unavailable);
            metadata.set("expected", test.assertions());
            metadata.set("requestHashes", JSON.valueToTree(actual.requestHashes()));
            metadata.set("reply", actual.reply());
            metadata.set("timings", JSON.valueToTree(actual.timings()));
            var events = new ArrayList<StudioRunner.Event>();
            events.add(new StudioRunner.Event("发布评测", 0, StudioEvidence.copy(metadata)));
            if (actual.events() != null) for (var event : actual.events()) if (event != null)
                events.add(new StudioRunner.Event(StudioEvidence.mask(Objects.toString(event.kind(), "")),
                        event.round(), StudioEvidence.copy(event)));
            var errors = new ArrayList<>(grade.errors());
            if (actual.reasons() != null) errors.addAll(actual.reasons());
            var reply = actual.reply() == null ? "" : actual.reply().path("text").asText("");
            var result = new StudioRunner.Result(events, StudioEvidence.copy(reply).asText(), status,
                    errors.stream().filter(Objects::nonNull).map(StudioEvidence::mask).toList(), elapsed, List.of());
            String body = canonical(result);
            String bodyHash = RuntimeManifest.sha256(body);
            long seq;
            try (var c = legacy.connect()) {
                c.setAutoCommit(false);
                try (var q = c.prepareStatement("INSERT INTO studio_runs VALUES(NULL,?,?,?,?,?,?,?,?,?,?)")) {
                    q.setLong(1, clock.getAsLong()); q.setString(2, candidate.baseHash());
                    q.setString(3, candidate.candidateHash()); q.setString(4, test.caseId()); q.setInt(5, 0);
                    q.setString(6, item.mode()); q.setString(7, StudioEvidence.mask(test.input()));
                    q.setString(8, status); q.setLong(9, elapsed); q.setString(10, body); q.executeUpdate();
                }
                try (var q = c.prepareStatement("SELECT last_insert_rowid()")) {
                    try (var r = q.executeQuery()) { r.next(); seq = r.getLong(1); }
                }
                c.commit();
            } catch (SQLException e) { throw new IllegalStateException("report save failed", e); }
            TaskView latest = store.task(taskId);
            boolean late = latest == null || latest.cancelled();
            if (!late) {
                store.saveRunMeta(seq, taskId, taskId, test.caseId(), item.arm(), item.mode(), item.trial(),
                        candidate.candidateHash(), candidate.baseHash(), task.suiteHash(), dependency,
                        grade.complete(), bodyHash, task.parentTaskId());
                String itemStatus = "通过".equals(status) ? "passed" : "timeout".equals(status) ? "timeout" : "failed";
                store.updateTaskItem(taskId, item.itemId(), itemStatus, seq,
                        errors.isEmpty() ? null : StudioEvidence.mask(String.join("; ", errors)),
                        bodyHash, item.attempts() + 1);
                store.saveEvidence(new EvidenceView(taskId, test.caseId(), item.arm(), item.mode(), item.trial(), seq,
                        candidate.candidateHash(), candidate.baseHash(), task.suiteHash(), dependency, status,
                        bodyHash, grade.complete(), clock.getAsLong()));
            }
        }
        if (!cancelled) {
            TaskView latest = store.task(taskId);
            if (latest != null && !latest.cancelled()) {
                boolean waiting = latest.items().stream().anyMatch(i -> i.status().equals("pending_verification"));
                store.updateTaskStatus(taskId, waiting ? "pending_verification" : "completed", false);
            }
        } else {
            store.updateTaskStatus(taskId, "cancelled", true);
        }
        return store.task(taskId);
    }

    private static EvaluationSuiteStore.Case toCase(JsonNode node) {
        if (node == null) return null;
        return new EvaluationSuiteStore.Case(node.path("caseId").asText(), node.path("input").asText(),
                node.path("context"), node.path("history"), node.path("clock").asText(), node.path("modelTurns"),
                node.path("fixtures"), node.path("assertions"));
    }

    public synchronized CompletableFuture<TaskView> runTaskAsync(String taskId) {
        var existing = running.get(taskId);
        if (existing != null && !existing.isDone()) return CompletableFuture.completedFuture(store.task(taskId));
        var future = CompletableFuture.supplyAsync(() -> runTaskNow(taskId), worker);
        running.put(taskId, future);
        future.whenComplete((value, error) -> running.remove(taskId, future));
        return future;
    }

    public TaskView cancelTask(String taskId) {
        TaskView task = store.task(taskId);
        if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        store.updateTaskStatus(taskId, "cancelled", true);
        for (var item : task.items()) {
            if (Set.of("planned", "queued", "running").contains(item.status())) {
                store.updateTaskItem(taskId, item.itemId(), "cancelled", item.reportSeq(), item.error(),
                        item.evidenceHash(), item.attempts());
            }
        }
        var future = running.get(taskId);
        if (future != null) future.cancel(true);
        return store.task(taskId);
    }

    public TaskView deriveFailedTask(String parentTaskId) {
        TaskView parent = store.task(parentTaskId);
        if (parent == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        var failed = parent.items().stream().filter(i -> !"passed".equals(i.status())).toList();
        if (failed.isEmpty()) throw conflict("没有失败项可派生重跑");
        String taskId = "task-" + UUID.randomUUID();
        long now = clock.getAsLong();
        ObjectNode plan = parent.plan().deepCopy();
        plan.put("parentTaskId", parentTaskId);
        plan.put("derivedAt", now);
        var items = new ArrayList<TaskItemView>();
        int itemId = 0;
        for (var item : failed) {
            if (item.status().equals("cancelled")) continue;
            items.add(new TaskItemView(itemId, item.caseId(), item.arm(), item.mode(), item.trial(),
                    "planned", null, null, null, 0));
            itemId++;
        }
        if (items.isEmpty()) {
            for (var item : parent.items()) items.add(new TaskItemView(itemId++, item.caseId(), item.arm(),
                    item.mode(), item.trial(), "planned", null, null, null, 0));
        }
        ObjectNode derivedPlan = JSON.createObjectNode();
        derivedPlan.setAll(plan);
        derivedPlan.put("itemCount", items.size());
        var derived = new TaskView(taskId, parentTaskId, parent.purpose(), parent.candidateHash(),
                parent.baselineHash(), parent.suiteHash(), derivedPlan, "queued", true, now, now, false, items);
        store.saveTask(derived);
        return derived;
    }

    public void recoverTasks() {
        for (var task : store.tasks()) {
            if (task.cancelled() || task.diagnostic() || task.parentTaskId() != null) continue;
            if (!Set.of("queued", "running").contains(task.status())) continue;
            boolean runnable = false;
            for (var item : task.items()) {
                if (item.status().equals("running") || item.status().equals("dispatched")) {
                    // An external call may have happened: never double-charge automatically.
                    store.updateTaskItem(task.taskId(), item.itemId(), "pending_verification", item.reportSeq(),
                            "外呼状态未知，等待核实", item.evidenceHash(), item.attempts());
                } else if (item.status().equals("planned") || item.status().equals("queued")) {
                    runnable = true;
                }
            }
            if (runnable) runTaskAsync(task.taskId());
            else {
                var latest = store.task(task.taskId());
                if (latest.items().stream().anyMatch(i -> i.status().equals("pending_verification")))
                    store.updateTaskStatus(task.taskId(), "pending_verification", false);
                else if (latest.items().stream().allMatch(i -> Set.of("passed", "failed",
                        "timeout", "cancelled").contains(i.status())))
                    store.updateTaskStatus(task.taskId(), "completed", false);
            }
        }
    }

    // ---------- readiness / evidence gate ----------

    public Readiness readiness(Candidate candidate) {
        var blockers = new ArrayList<String>(candidate.blockers());
        var active = service.activeManifest();
        if (active == null || !active.contentHash().equals(candidate.baseHash())
                || service.activeReleaseSeq() != candidate.baseReleaseSeq()) blockers.add("baseline_changed");
        String dependency = dependencyHash(candidate);
        List<EvidenceView> acceptedEvidence = new ArrayList<>();
        String acceptedTask = null;
        var changes = candidate.changes();
        if (changes != null && changes.isObject()) {
            var names = new HashSet<String>();
            changes.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (!Set.of("skills", "prompts", "connections", "tools", "rollbackTo", "initial").contains(name))
                    blockers.add("unsupported_change_type:" + name);
            }
        }
        boolean rollback = changes != null && changes.has("rollbackTo");
        boolean chatChange = chatChanged(candidate, changes);
        if (chatChange) {
            // Assembly checks cannot establish actual chat replies or exit behavior.
            blockers.add("chat_behavior_unverified");
            var validation = store.chatValidation(candidate.candidateHash());
            if (validation == null) blockers.add("missing_chat_validation");
            else if (!Objects.equals(validation.get("dependencyHash"), dependency))
                blockers.add("chat_validation_stale");
        }
        // Choose the latest frozen regression batch for this candidate; never splice batches.
        TaskView task = store.tasks().stream()
                .filter(t -> "regression".equals(t.purpose()))
                .filter(t -> !t.diagnostic() && (t.parentTaskId() == null || t.parentTaskId().isBlank()))
                .filter(t -> candidate.candidateHash().equals(t.candidateHash()))
                .filter(t -> candidate.baseHash().equals(t.baselineHash()))
                .filter(t -> dependency.equals(t.plan().path("dependencyHash").asText()))
                .sorted(Comparator.comparingLong(TaskView::createdAt).reversed())
                .findFirst().orElse(null);
        if (task == null) {
            blockers.add("missing_regression_evidence");
            return new Readiness(false, List.copyOf(blockers), null, "缺少冻结回归批次", "missing", List.of());
        }
        acceptedTask = task.taskId();
        if (!versionsCurrent(task)) blockers.add("case_revision_changed");
        if (task.cancelled() || !"completed".equals(task.status())) {
            blockers.add("regression_task_incomplete:" + task.taskId());
            return new Readiness(false, List.copyOf(blockers), acceptedTask, "回归批次未完成", task.status(), List.of());
        }
        List<EvaluationSuiteStore.Case> cases;
        try {
            cases = suites.read(task.suiteHash());
        } catch (Exception invalidSuite) {
            blockers.add("invalid_or_missing_suite");
            return new Readiness(false, List.copyOf(blockers), acceptedTask, "冻结用例集缺失", task.status(), List.of());
        }
        // Formal minimum set cannot be removed or weakened under the same case ID.
        for (var entry : CRITICAL.entrySet()) {
            var minimum = entry.getValue();
            var actual = cases.stream().filter(c -> c.caseId().equals(entry.getKey())).findFirst().orElse(null);
            if (actual == null || !actual.input().equals(minimum.path("input").asText())
                    || !includes(actual.assertions(), minimum.path("assertions"))) {
                blockers.add("minimum_coverage_missing:" + entry.getKey());
            }
        }
        // New/changed skills must keep an associated target case in the frozen suite.
        Set<String> changedSkillIds = new LinkedHashSet<>();
        for (var change : changesOf(changes)) {
            if (!"skill".equals(change.path("kind").asText())) continue;
            String action = change.path("action").asText("update");
            if (!Set.of("update", "disable", "restore", "delete").contains(action))
                blockers.add("unsupported_skill_action:" + action);
            if ("update".equals(action) || "restore".equals(action)) changedSkillIds.add(change.path("id").asText());
        }
        if (!rollback) for (String id : changedSkillIds) {
            var skill = candidate.manifest().skills().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
            if (skill == null) { blockers.add("missing_skill:" + id); continue; }
            var revision = store.skill(id, (int) skill.revision());
            if (revision == null) { blockers.add("target_association_missing:" + id); continue; }
            checkSingle(candidate, revision, dependency, blockers, acceptedEvidence);
            boolean linked = cases.stream().anyMatch(row -> row.group().equals("target")
                    && row.assertions().has("replyContains")
                    && revision.examples().stream().anyMatch(e -> e.input() != null && e.input().equals(row.input())));
            if (!linked) blockers.add("target_association_missing:" + id);
        }
        Map<String, TaskItemView> items = new LinkedHashMap<>();
        for (var item : task.items()) items.put(key(item.caseId(), item.arm(), item.mode(), item.trial()), item);
        Map<String, JsonNode> reports = new HashMap<>();
        Set<String> missingItems = new LinkedHashSet<>();
        for (var row : cases) {
            for (String arm : List.of("baseline", "candidate")) {
                boolean oldPositive = !CRITICAL.containsKey(row.caseId()) && row.group().equals("target")
                        && !("baseline".equals(arm) && newlyRouted(row, service.manifestForHash(candidate.baseHash()), candidate.manifest()))
                        && (arm.equals("baseline") == !rollback);
                for (int trial = 0; trial < 3; trial++) {
                    for (String mode : List.of("replay", "model")) {
                        if ("replay".equals(mode) && trial > 0) continue;
                        String k = key(row.caseId(), arm, mode, trial);
                        var item = items.get(k);
                        if (item == null) { blockers.add("missing_evidence:" + k); missingItems.add(k); continue; }
                        if (!"passed".equals(item.status())) {
                            if ("passed".equals(item.status())) continue;
                            // Read the frozen report to distinguish the single allowed old-positive gap.
                            JsonNode report = report(item.reportSeq());
                            boolean onlyMissingPositive = oldPositive && report != null
                                    && report.path("status").asText().equals("失败")
                                    && report.at("/events/0/data/onlyMissingPositive").asBoolean(false);
                            if (!onlyMissingPositive) {
                                if (CRITICAL.containsKey(row.caseId()))
                                    blockers.add("critical_failure:" + row.caseId() + ":" + arm + ":" + mode + ":" + trial);
                                else if ("baseline".equals(arm) || "candidate".equals(arm))
                                    blockers.add("failure:" + row.caseId() + ":" + arm + ":" + mode + ":" + trial);
                                continue;
                            }
                        }
                        String evidenceError = verifyEvidence(item, task, candidate, dependency);
                        if (evidenceError != null) { blockers.add(evidenceError); continue; }
                        JsonNode body = reports.computeIfAbsent(String.valueOf(item.reportSeq()),
                                rk -> report(item.reportSeq()));
                        if (body == null) { blockers.add("missing_report:" + k); continue; }
                        if (!accepted(item, row, body, oldPositive))
                            blockers.add("evidence_not_accepted:" + k);
                        acceptedEvidence.add(new EvidenceView(task.taskId(), row.caseId(), arm, mode, trial,
                                item.reportSeq(), candidate.candidateHash(), candidate.baseHash(), task.suiteHash(),
                                dependency, body.path("status").asText(), item.evidenceHash(), true, clock.getAsLong()));
                    }
                }
            }
        }
        // Gain/stability description uses the same batch; it never substitutes pass/fail.
        String summary = blockerSummary(blockers);
        boolean ready = blockers.isEmpty();
        return new Readiness(ready, List.copyOf(new LinkedHashSet<>(blockers)), acceptedTask, summary,
                task.status(), List.copyOf(acceptedEvidence));
    }

    private void checkSingle(Candidate candidate, SkillRevision revision, String dependency,
                             List<String> blockers, List<EvidenceView> evidence) {
        reporting().checkSingle(candidate, revision, dependency, blockers, evidence, this::versionsCurrent, clock);
    }

    private static String key(String caseId, String arm, String mode, int trial) {
        return caseId + "|" + arm + "|" + mode + "|" + trial;
    }

    private boolean chatChanged(Candidate candidate, JsonNode changes) {
        return reporting().chatChanged(candidate, changes);
    }

    private SkillPlatformEvaluationReporting reporting() {
        return new SkillPlatformEvaluationReporting(legacy, store, service, suites);
    }

    private String verifyEvidence(TaskItemView item, TaskView task, Candidate candidate, String dependency) {
        return reporting().verifyEvidence(item, task, candidate, dependency);
    }

    private JsonNode report(Long seq) { return reporting().report(seq); }

    private static boolean accepted(TaskItemView item, EvaluationSuiteStore.Case row, JsonNode body,
                                    boolean oldPositive) {
        return SkillPlatformEvaluationReporting.accepted(item, row, body, oldPositive);
    }

    private static boolean includes(JsonNode actual, JsonNode minimum) {
        return SkillPlatformEvaluationReporting.includes(actual, minimum);
    }

    private static String blockerSummary(List<String> blockers) {
        return SkillPlatformEvaluationReporting.blockerSummary(blockers);
    }

    public ChatValidation validateChat(Candidate candidate) {
        return reporting().validateChat(candidate, dependencyHash(candidate));
    }

    public Summary summary(String taskId) { return reporting().summary(taskId); }

    void close() { worker.shutdownNow(); }
}
