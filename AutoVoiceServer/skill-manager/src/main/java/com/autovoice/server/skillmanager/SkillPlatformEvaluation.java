package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.autovoice.server.skillmcp.SkillRoutingPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Frozen evaluation plans, recoverable tasks, evidence gate and release readiness. */
final class SkillPlatformEvaluation {
    private static final Set<String> RESERVED = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            "mcp_tools_get", "mcp_tools_execute");

    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final EvaluationSuiteStore suites;
    private final SkillPlatformPreviewService preview;
    private final PlatformManifests manifests;
    private final StudioEvaluationClient evaluations;
    private final RuntimeManifestClient runtime;
    private final java.util.function.LongSupplier clock;
    private final ExecutorService worker;
    private final Map<String, Future<?>> running = new ConcurrentHashMap<>();

    SkillPlatformEvaluation(SqliteSkillStore legacy, SkillPlatformStore store, PlatformManifests manifests, SkillPlatformPreviewService preview,
                            StudioEvaluationClient evaluations, RuntimeManifestClient runtime,
                            java.util.function.LongSupplier clock) {
        this.legacy = legacy;
        this.store = store;
        this.suites = new EvaluationSuiteStore(legacy);
        this.manifests = manifests;
        this.preview = preview;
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
        return EvaluationPlanCompiler.dependencyHash(candidate);
    }

    TaskView createTask(TaskRequest request) {
        return new EvaluationPlanCompiler(store, manifests, suites, evaluations, clock).createTask(request);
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

    // Diagnostic execution uses only the saved revision and recorded model/tool responses.
    // It never creates a candidate or writes evidence that could qualify a release.
    StudioRunner.Result trial(String id, int revision, String input) {
        var skill = store.latestSkill(id);
        if (skill == null || skill.revision() != revision) throw conflict("草稿已变化，请重新加载后试跑");
        if (input == null || input.isBlank()) throw bad("请输入试跑话术");
        var frozen = EvaluationPlanCompiler.toCase(EvaluationPlanCompiler.replayFor(store.latestCases(), input.strip()).body());
        var preview = this.preview.compileTrial(skill);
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
        RuntimeManifest baseline = manifests.evaluationBaseline(candidate);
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
        String baselinePrompt = manifests.promptForManifest(manifests.manifestForHash(candidate.baseHash()), "business");
        String candidatePrompt = manifests.promptForManifest(candidateManifest, "business");
        boolean cancelled = false;
        for (var item : task.items()) {
            TaskView current = store.task(taskId);
            if (current == null || current.cancelled()) { cancelled = true; break; }
            if (!"planned".equals(item.status()) && !"queued".equals(item.status())) continue;
            if (!store.claimTaskItem(taskId, item.itemId())) continue;
            EvaluationSuiteStore.Case test = "single".equals(task.purpose()) || "tool-validation".equals(task.purpose())
                    ? EvaluationPlanCompiler.toCase(singleCases.get(item.caseId())) : suiteCases.get(item.caseId());
            if (test == null) {
                store.updateTaskItem(taskId, item.itemId(), "failed", null, "缺少冻结用例", null, item.attempts() + 1);
                continue;
            }
            boolean armBaseline = "baseline".equals(item.arm());
            var manifest = armBaseline ? baseline : candidateManifest;
            String prompt = armBaseline ? baselinePrompt : candidatePrompt;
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

    public CompletableFuture<TaskView> runTaskAsync(String taskId) {
        // Reserve per task before dispatch. Neither scheduling nor a gateway call needs a global lock.
        var future = new CompletableFuture<TaskView>();
        if (running.compute(taskId, (id, prior) -> prior == null || prior.isDone() ? future : prior) != future)
            return CompletableFuture.completedFuture(store.task(taskId));
        future.whenComplete((value, error) -> running.remove(taskId, future));
        try {
            return future.completeAsync(() -> runTaskNow(taskId), worker);
        } catch (RuntimeException rejected) {
            future.completeExceptionally(rejected);
            throw rejected;
        }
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
        var active = manifests.activeManifest();
        if (active == null || !active.contentHash().equals(candidate.baseHash())
                || manifests.activeReleaseSeq() != candidate.baseReleaseSeq()) blockers.add("baseline_changed");
        String dependency = dependencyHash(candidate);
        List<EvidenceView> acceptedEvidence = new ArrayList<>();
        String acceptedTask = null;
        var changes = candidate.changes();
        if (changes != null && changes.isObject()) {
            var names = new HashSet<String>();
            changes.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (!Set.of("skills", "prompts", "connections", "tools", "rollbackTo", "initial", "recoveryBuild").contains(name))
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
        var baseline = manifests.evaluationBaseline(candidate);
        if (baseline == null) return new Readiness(false, List.of("baseline_unavailable"), acceptedTask,
                "冻结基线缺失或撤销水位变化", task.status(), List.of());
        // Formal minimum set cannot be removed or weakened under the same case ID.
        for (var entry : EvaluationPlanCompiler.CRITICAL.entrySet()) {
            var minimum = entry.getValue();
            var actual = cases.stream().filter(c -> c.caseId().equals(entry.getKey())).findFirst().orElse(null);
            if (actual == null || !actual.input().equals(minimum.path("input").asText())
                    || !includes(actual.assertions(), minimum.path("assertions"))) {
                blockers.add("minimum_coverage_missing:" + entry.getKey());
            }
        }
        // New/changed skills must keep an associated target case in the frozen suite.
        Set<String> changedSkillIds = new LinkedHashSet<>();
        for (var change : EvaluationPlanCompiler.changesOf(changes)) {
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
                boolean oldPositive = !EvaluationPlanCompiler.CRITICAL.containsKey(row.caseId()) && row.group().equals("target")
                        && !("baseline".equals(arm) && newlyRouted(row, baseline, candidate.manifest()))
                        && (arm.equals("baseline") == !rollback);
                for (int trial = 0; trial < 3; trial++) {
                    for (String mode : List.of("replay", "model")) {
                        if ("replay".equals(mode) && trial > 0) continue;
                        String k = key(row.caseId(), arm, mode, trial);
                        var item = items.get(k);
                        if (item == null) { blockers.add("missing_evidence:" + k); missingItems.add(k); continue; }
                        if (!"passed".equals(item.status())) {
                            // Read the frozen report to distinguish the single allowed old-positive gap.
                            JsonNode report = report(item.reportSeq());
                            boolean onlyMissingPositive = oldPositive && report != null
                                    && report.path("status").asText().equals("失败")
                                    && report.at("/events/0/data/onlyMissingPositive").asBoolean(false);
                            if (!onlyMissingPositive) {
                                if (EvaluationPlanCompiler.CRITICAL.containsKey(row.caseId()))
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
                                dependency, body.path("status").asText(), item.evidenceHash(), true, task.createdAt()));
                    }
                }
            }
        }
        reporting().verifyStoredEvidence(acceptedEvidence, blockers);
        // Gain/stability description uses the same batch; it never substitutes pass/fail.
        String summary = blockerSummary(blockers);
        boolean ready = blockers.isEmpty();
        return new Readiness(ready, List.copyOf(new LinkedHashSet<>(blockers)), acceptedTask, summary,
                task.status(), List.copyOf(acceptedEvidence));
    }

    private void checkSingle(Candidate candidate, SkillRevision revision, String dependency,
                             List<String> blockers, List<EvidenceView> evidence) {
        reporting().checkSingle(candidate, revision, dependency, blockers, evidence, this::versionsCurrent);
    }

    private static String key(String caseId, String arm, String mode, int trial) {
        return caseId + "|" + arm + "|" + mode + "|" + trial;
    }

    private boolean chatChanged(Candidate candidate, JsonNode changes) {
        return reporting().chatChanged(candidate, changes);
    }

    private SkillPlatformEvaluationReporting reporting() {
        return new SkillPlatformEvaluationReporting(legacy, store, manifests, suites);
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
