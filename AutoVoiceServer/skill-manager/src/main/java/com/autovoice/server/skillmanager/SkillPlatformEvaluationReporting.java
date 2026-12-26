package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Evidence integrity verification, chat-scope isolation validation, and paired evaluation summaries
 * for {@link SkillPlatformEvaluation}.
 */
final class SkillPlatformEvaluationReporting {
    private static final Set<String> RESERVED = SkillPlatformRules.RESERVED_TOOL_NAMES;

    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final PlatformManifests manifests;
    private final EvaluationSuiteStore suites;

    SkillPlatformEvaluationReporting(SqliteSkillStore legacy, SkillPlatformStore store,
                                     PlatformManifests manifests, EvaluationSuiteStore suites) {
        this.legacy = legacy;
        this.store = store;
        this.manifests = manifests;
        this.suites = suites;
    }

    void verifyStoredEvidence(List<EvidenceView> evidence, List<String> blockers) {
        // Use the original persisted evidence timestamps. A report without its matching
        // evidence row (or a changed row during gateway I/O) cannot grant a release.
        var persisted = new HashMap<Long, EvidenceView>();
        for (String taskId : evidence.stream().map(EvidenceView::taskId).distinct().toList()) {
            for (var row : store.evidenceForTask(taskId)) {
                if (persisted.put(row.reportSeq(), row) != null) blockers.add("duplicate_evidence:" + row.reportSeq());
            }
        }
        for (int i = 0; i < evidence.size(); i++) {
            var expected = evidence.get(i);
            var saved = persisted.get(expected.reportSeq());
            if (saved == null || !saved.equals(new EvidenceView(expected.taskId(), expected.caseId(), expected.arm(),
                    expected.mode(), expected.trial(), expected.reportSeq(), expected.candidateHash(),
                    expected.baselineHash(), expected.suiteHash(), expected.dependencyHash(), expected.status(),
                    expected.bodyHash(), expected.complete(), saved.createdAt()))) {
                blockers.add("missing_or_changed_evidence:" + expected.reportSeq());
            } else evidence.set(i, saved);
        }
    }

    String verifyEvidence(TaskItemView item, TaskView task, Candidate candidate, String dependency) {
        if (item.reportSeq() == null) return "missing_report:" + item.caseId();
        try (var c = legacy.connect();
             var q = c.prepareStatement("""
                SELECT r.body, m.task_id, m.batch_id, m.candidate_hash, m.baseline_hash, m.suite_hash,
                       m.dependency_hash, m.body_hash, m.parent_task_id, m.complete,
                       m.case_id, m.arm, m.mode, m.trial
                FROM studio_runs r LEFT JOIN platform_run_meta m ON m.run_seq=r.seq WHERE r.seq=?
                """)) {
            q.setLong(1, item.reportSeq());
            try (var r = q.executeQuery()) {
                if (!r.next()) return "tampered_report:" + item.caseId();
                String body = r.getString(1);
                if (body == null || !RuntimeManifest.sha256(body).equals(item.evidenceHash())) {
                    return "tampered_report:" + item.caseId();
                }
                if (!task.taskId().equals(r.getString("task_id"))
                        || !task.taskId().equals(r.getString("batch_id"))
                        || r.getInt("complete") != 1 || !item.caseId().equals(r.getString("case_id"))
                        || !item.arm().equals(r.getString("arm")) || !item.mode().equals(r.getString("mode"))
                        || item.trial() != r.getInt("trial")
                        || !candidate.candidateHash().equals(r.getString("candidate_hash"))
                        || !candidate.baseHash().equals(r.getString("baseline_hash"))
                        || !task.suiteHash().equals(r.getString("suite_hash"))
                        || !dependency.equals(r.getString("dependency_hash"))
                        || r.getString("parent_task_id") != null
                        || !Objects.equals(r.getString("body_hash"), RuntimeManifest.sha256(body))) {
                    return "mixed_batch_evidence:" + item.caseId();
                }
            }
        } catch (SQLException e) {
            return "evidence_read_failed:" + item.caseId();
        }
        return null;
    }

    JsonNode report(Long seq) {
        if (seq == null) return null;
        try (var c = legacy.connect(); var q = c.prepareStatement("SELECT body FROM studio_runs WHERE seq=?")) {
            q.setLong(1, seq);
            try (var r = q.executeQuery()) { return r.next() ? JSON.readTree(r.getString(1)) : null; }
        } catch (SQLException | IOException e) { return null; }
    }

    static boolean accepted(TaskItemView item, EvaluationSuiteStore.Case row, JsonNode body, boolean oldPositive) {
        if (body == null) return false;
        String status = body.path("status").asText();
        JsonNode scope = body.at("/events/0/data");
        if (!"未采集".equals(scope.path("device").asText()) || !"已采集".equals(scope.path("model").asText())
                || !(StudioNavigationEvidence.requested(row) ? "已核验" : "未采集")
                .equals(scope.path("protocol").asText())) return false;
        if ("通过".equals(status)) return item.status().equals("passed");
        return oldPositive && "失败".equals(status) && scope.path("onlyMissingPositive").asBoolean(false);
    }

    static boolean includes(JsonNode actual, JsonNode minimum) {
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
            for (var value : minimum) if (!values.contains(value)) return false;
            return actual.isArray();
        }
        return minimum.equals(actual);
    }

    static String blockerSummary(List<String> blockers) {
        if (blockers.isEmpty()) return "证据齐全";
        return blockers.stream().limit(5).reduce((a, b) -> a + "; " + b).orElse("存在阻塞");
    }

    ChatValidation validateChat(Candidate candidate, String dependency) {
        var blockers = new ArrayList<String>();
        var checks = new LinkedHashMap<String, Object>();
        var manifest = candidate.manifest();
        Set<String> llmSources = new HashSet<>();
        manifest.sources().forEach(s -> llmSources.add(s.id()));
        Set<String> chatSources = new HashSet<>();
        manifest.chatSources().forEach(s -> chatSources.add(s.id()));
        for (String id : chatSources) if (llmSources.contains(id)) blockers.add("cross_scope_source:" + id);
        boolean chatRoute = manifest.routes().stream().anyMatch(r -> "chat".equals(r.range()));
        long chatSkills = manifest.skills().stream().filter(s -> "chat".equals(s.range())).count();
        for (var grant : manifest.grants()) {
            var skill = manifest.skills().stream().filter(s -> s.id().equals(grant.skillId())).findFirst().orElse(null);
            if (skill == null) continue;
            if ("chat".equals(skill.range())) {
                for (var ref : grant.tools()) {
                    if (!chatSources.contains(ref.sourceId()) || llmSources.contains(ref.sourceId())) {
                        blockers.add("cross_domain_tool:" + ref.key());
                    }
                }
            } else {
                for (var ref : grant.tools()) {
                    if (chatSources.contains(ref.sourceId())) blockers.add("business_grant_uses_chat_source:" + ref.key());
                }
            }
        }
        for (var source : manifest.sources()) {
            for (var tool : source.tools()) {
                if (RESERVED.contains(tool.name())) blockers.add("reserved_tool:" + source.id() + "/" + tool.name());
            }
        }
        for (var source : manifest.chatSources()) {
            for (var tool : source.tools()) {
                if (RESERVED.contains(tool.name())) blockers.add("reserved_tool:" + source.id() + "/" + tool.name());
            }
        }
        Map<String, FunctionTool> chatTools = new LinkedHashMap<>();
        for (var source : manifest.chatSources()) {
            for (var tool : source.tools()) chatTools.put(source.id() + "/" + tool.name(), tool);
        }
        var assembled = SkillRequestAssembler.assemble("chat", "你好", null,
                manifests.promptForManifest(manifest, "business"), manifests.promptForManifest(manifest, "chat"),
                "", manifest.skills(), manifest.routes(), manifest.grants(), manifest.chatSources(), chatTools);
        boolean businessToolLeaked = assembled.tools().stream().anyMatch(t ->
                manifest.sources().stream().anyMatch(s -> s.tools().stream().anyMatch(st -> st.name().equals(t.name()))));
        if (businessToolLeaked && !manifest.chatSources().isEmpty()) blockers.add("chat_assembly_leak");
        if (!Set.of("chat", "none", "clarify").contains(assembled.decision().kind().name().toLowerCase())) {
            blockers.add("chat_assembly_route_not_chat");
        }
        checks.put("normalReply", "not_tested");
        checks.put("exitToolHandledByChatProvider", "not_tested");
        checks.put("crossDomainIsolation", blockers.stream().noneMatch(b -> b.contains("cross") || b.contains("leak")));
        checks.put("chatRoute", chatRoute);
        checks.put("chatSkills", (int) chatSkills);
        checks.put("tools", assembled.tools().stream().map(FunctionTool::name).toList());
        checks.put("promptHash", RuntimeManifest.sha256(assembled.prompt()));
        boolean passed = blockers.isEmpty();
        String evidenceHash = RuntimeManifest.sha256(canonical(Map.of("candidate", candidate.candidateHash(),
                "dependency", dependency, "checks", checks)));
        if (passed) store.saveChatValidation(candidate.candidateHash(), dependency, evidenceHash, checks);
        return new ChatValidation(candidate.candidateHash(), passed, evidenceHash, checks, List.copyOf(blockers));
    }

    Summary summary(String taskId) {
        TaskView task = store.task(taskId);
        if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        var evidence = store.evidenceForTask(taskId);
        Map<String, Map<String, String>> byCase = new TreeMap<>();
        for (var row : evidence) {
            if (!"replay".equals(row.mode()) && !"model".equals(row.mode())) continue;
            byCase.computeIfAbsent(row.caseId(), k -> new HashMap<>())
                    .put(row.arm() + "|" + row.mode() + "|" + row.trial(), row.status());
        }
        var rows = new ArrayList<Map<String, Object>>();
        int targetGain = 0, targetMaintain = 0, targetRegression = 0, targetPersistent = 0;
        int regressionPass = 0, regressionFail = 0;
        int pairedReplay = 0, pairedModel = 0;
        boolean anyTarget = false;
        var changedSkill = task.plan().path("skillId").asText("");
        for (var entry : byCase.entrySet()) {
            String caseId = entry.getKey();
            var m = new LinkedHashMap<String, String>();
            boolean modelPaired = false;
            for (int trial = 0; trial < 3; trial++) {
                String a = entry.getValue().get("baseline|model|" + trial);
                String b = entry.getValue().get("candidate|model|" + trial);
                if (a != null && b != null) {
                    modelPaired = true;
                    pairedModel++;
                    m.put("trial" + (trial + 1), verdict(a, b));
                }
            }
            String ar = entry.getValue().get("baseline|replay|0");
            String br = entry.getValue().get("candidate|replay|0");
            boolean replayPaired = ar != null && br != null;
            if (replayPaired) pairedReplay++;
            boolean target = false;
            try {
                var cases = task.suiteHash().startsWith("single:") ? List.<EvaluationSuiteStore.Case>of()
                        : suites.read(task.suiteHash());
                target = cases.stream().anyMatch(c -> c.caseId().equals(caseId) && c.group().equals("target"))
                        || !changedSkill.isBlank();
            } catch (Exception ignored) {}
            String aStatus = firstStatus(entry.getValue(), "baseline");
            String bStatus = firstStatus(entry.getValue(), "candidate");
            String verdict = replayPaired ? verdict(ar, br) : modelVerdict(entry.getValue());
            var row = new LinkedHashMap<String, Object>();
            row.put("caseId", caseId);
            row.put("group", target ? "target" : "regression");
            row.put("baseline", aStatus);
            row.put("candidate", bStatus);
            row.put("verdict", verdict);
            row.put("trials", m);
            row.put("pairedReplay", replayPaired);
            row.put("pairedModel", modelPaired);
            rows.add(row);
            if (target) {
                anyTarget = true;
                switch (verdict) {
                    case "修复" -> targetGain++;
                    case "保持" -> targetMaintain++;
                    case "退化" -> targetRegression++;
                    default -> targetPersistent++;
                }
            } else if ("通过".equals(bStatus) || "保持".equals(verdict)) regressionPass++;
            else regressionFail++;
        }
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("gain", targetGain);
        target.put("maintain", targetMaintain);
        target.put("regression", targetRegression);
        target.put("persistentFailure", targetPersistent);
        target.put("pairedModelRounds", pairedModel);
        target.put("pairedReplayRounds", pairedReplay);
        boolean gainProven = anyTarget && targetGain > 0 && targetRegression == 0;
        target.put("gainProven", gainProven);
        target.put("note", anyTarget && targetGain == 0 ? "未证明新增收益" : "");
        Map<String, Object> regression = new LinkedHashMap<>();
        regression.put("pass", regressionPass);
        regression.put("fail", regressionFail);
        Map<String, Object> groups = new LinkedHashMap<>();
        groups.put("totalRows", rows.size());
        groups.put("denominator", "按用例及配对轮次分别统计；缺证不计通过，三轮不作为三个独立用例");
        return new Summary(groups, target, regression, rows, gainProven,
                targetRegression > 0 || regressionFail > 0 ? "存在退化"
                        : anyTarget && targetGain == 0 ? "未证明新增收益" : "可复核");
    }

    private static String firstStatus(Map<String, String> map, String arm) {
        String replay = map.get(arm + "|replay|0");
        if (replay != null) return replay;
        for (String key : map.keySet()) if (key.startsWith(arm + "|")) return map.get(key);
        return "缺证";
    }

    private static String verdict(String a, String b) {
        if (a == null || b == null) return "缺证";
        if ("通过".equals(a) && "通过".equals(b)) return "保持";
        if ("通过".equals(a) && !"通过".equals(b)) return "退化";
        if (!"通过".equals(a) && "通过".equals(b)) return "修复";
        return "持续失败";
    }

    private static String modelVerdict(Map<String, String> m) {
        return "缺证";
    }

    void checkSingle(Candidate candidate, SkillRevision revision, String dependency,
                     List<String> blockers, List<EvidenceView> evidence,
                     java.util.function.Predicate<TaskView> versionsCurrent) {
        String id = revision.id();
        TaskView batch = store.tasks().stream().filter(t -> "single".equals(t.purpose())
                && !t.diagnostic() && t.parentTaskId() == null
                && candidate.candidateHash().equals(t.candidateHash())
                && candidate.baseHash().equals(t.baselineHash())
                && dependency.equals(t.plan().path("dependencyHash").asText())
                && ("single:" + id + ":" + revision.revision()).equals(t.suiteHash())).findFirst().orElse(null);
        if (batch == null || revision.examples().isEmpty()) {
            blockers.add("missing_single:" + id);
            return;
        }
        if (!versionsCurrent.test(batch)) blockers.add("case_revision_changed:" + id);
        if (batch.cancelled() || !"completed".equals(batch.status())
                || batch.items().size() != batch.plan().path("itemCount").asInt()
                || batch.items().stream().anyMatch(i -> !"passed".equals(i.status()))) {
            blockers.add("single_incomplete:" + id);
            return;
        }
        Set<String> checked = new HashSet<>();
        for (var item : batch.items()) {
            String error = verifyEvidence(item, batch, candidate, dependency);
            if (error != null) { blockers.add(error); return; }
            JsonNode body = report(item.reportSeq());
            if (body == null || !"通过".equals(body.path("status").asText())
                    || !"已采集".equals(body.at("/events/0/data/model").asText())
                    || !item.caseId().equals(body.at("/events/0/data/caseId").asText())
                    || !"candidate".equals(item.arm())) {
                blockers.add("invalid_single:" + id);
                return;
            }
            checked.add(item.caseId());
            evidence.add(new EvidenceView(batch.taskId(), item.caseId(), item.arm(), item.mode(), item.trial(),
                    item.reportSeq(), candidate.candidateHash(), candidate.baseHash(), batch.suiteHash(),
                    dependency, "通过", item.evidenceHash(), true, batch.createdAt()));
        }
        for (int i = 0; i < revision.examples().size(); i++) {
            if (!checked.contains("S" + i + "_" + id)) blockers.add("single_missing_case:" + id + ":" + i);
        }
    }

    boolean chatChanged(Candidate candidate, JsonNode changes) {
        if (changes != null) {
            for (var prompt : changes.path("prompts")) {
                if ("chat".equals(prompt.asText())) return true;
            }
            for (var connection : changes.path("connections")) {
                String id = connection.isTextual() ? connection.asText() : connection.path("id").asText();
                var connectionRevision = store.connection(id);
                if (connectionRevision != null && "chat".equals(connectionRevision.scope())) return true;
            }
            for (var skill : changes.path("skills")) {
                String id = skill.isTextual() ? skill.asText() : skill.path("id").asText();
                var latest = store.latestSkill(id);
                if (latest != null && "chat".equals(latest.range())) return true;
            }
        }
        var baseline = manifests.manifestForHash(candidate.baseHash());
        return baseline == null || !Objects.equals(baseline.chatPromptHash(), candidate.manifest().chatPromptHash())
                || !baseline.chatSources().equals(candidate.manifest().chatSources());
    }
}
