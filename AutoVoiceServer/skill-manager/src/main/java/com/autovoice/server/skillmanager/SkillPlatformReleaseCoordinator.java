package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Candidate creation, release confirmation, receipt verification, retry, failure recovery,
 * rollback, and runtime platform config projection.
 */
final class SkillPlatformReleaseCoordinator {
    private final ReleaseProjection projection;
    private final ReleaseTransitions transitions;
    private final SkillCandidates candidates;
    // Serialize publication changes with initial baseline alignment, including refreshes from reads.
    private final PlatformManifests manifests;
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformEvaluation evaluation;
    private final RuntimeManifestClient runtime;
    private final SkillWebhookNotifier notifier;
    private final LongSupplier clock;

    SkillPlatformReleaseCoordinator(PlatformManifests manifests, SqliteSkillStore legacy,
                                    SkillPlatformStore store, SkillManifestCompiler compiler,
                                    SkillPlatformEvaluation evaluation, RuntimeManifestClient runtime,
                                    SkillWebhookNotifier notifier, LongSupplier clock) {
        this.manifests = manifests;
        this.legacy = legacy;
        transitions = new ReleaseTransitions(store, manifests);
        projection = new ReleaseProjection(store, manifests, legacy, clock);
        this.store = store;
        this.compiler = compiler;
        this.evaluation = evaluation;
        this.runtime = runtime;
        this.notifier = notifier;
        this.clock = clock;
        candidates = new SkillCandidates(manifests, store, compiler, evaluation, clock);
    }

    CandidateView createCandidate(ChangeRequest request) { return candidates.createCandidate(request); }
    CandidateView candidateView(String hash) { return candidates.candidateView(hash); }
    CandidateView candidateView(Candidate candidate) { return candidates.candidateView(candidate); }
    List<CandidateView> candidates() { return candidates.candidates(); }

    // ---------- confirmation / release / recovery ----------

    // A binary update changes the attested digest even if all published inputs are identical.
    // Keep the old release immutable and require the normal per-instance receipt for the new one.
    ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        synchronized (manifests) {
            return confirmBuildLocked(seq, expectedBuild, actor, session);
        }
    }

    private ReleaseView confirmBuildLocked(long seq, String expectedBuild, String actor, String session) {
        var active = manifests.activeManifest();
        var prior = store.release(seq);
        if (!manifests.migrationAllowed() || runtime == null || seq <= 0 || prior == null || !"active".equals(prior.status())
                || store.latestReleaseSeq() != seq || manifests.activeReleaseSeq() != seq || active == null
                || !active.contentHash().equals(prior.contentHash())
                || !active.contentHash().equals(manifests.desiredManifest().contentHash())) {
            throw SkillPlatformRules.conflict("必须先核对当前生效版本");
        }
        var installed = runtime.installation();
        var targets = prior.targets().stream().map(TargetView::instanceId).toList();
        if (targets.size() != 1 || !targets.equals(runtime.instanceIds()) || installed == null
                || !targets.contains(installed.instanceId()) || !Objects.equals(expectedBuild, installed.buildSha())
                || !PlatformManifests.sameReleaseNewBuild(active, installed)) {
            throw SkillPlatformRules.conflict("仅允许同一实例、同一发布内容的网关构建更新");
        }
        var next = seq + 1;
        var id = "build-" + next + "-" + expectedBuild.substring(0, 8);
        var manifest = installed.withRelease(next, id);
        var business = manifests.promptForManifest(active, "business");
        var chat = manifests.promptForManifest(active, "chat");
        legacy.transaction(() -> {
            manifests.storeManifestArtifacts(manifest, business, chat);
            String reason = "更新网关构建，保留已发布技能及工具";
            var release = store.createRelease(id, seq, active.contentHash(), manifest.contentHash(),
                    manifest.contentHash(), canonical(manifest), "confirmed", null, reason, actor,
                    SkillPlatformRules.safeSession(session), null, null, targets);
            if (release.seq() != next) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
            store.setReleaseConfirmed(next, clock.getAsLong());
            store.setSetting("platform_desired_manifest", canonical(manifest));
            store.setSetting("platform_desired_release_seq", Long.toString(next));
            store.addReleaseEvent(next, "build_confirmed", actor, SkillPlatformRules.safeSession(session), reason,
                    Map.of("oldBuild", active.buildSha(), "newBuild", expectedBuild, "targets", targets));
            transitions.pending(next, targets);
            return null;
        });
        notifier.notifySkillChanged("platform");
        return refreshReceipts(next);
    }

    ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        synchronized (manifests) {
            return confirmCandidateLocked(candidateHash, request);
        }
    }

    private ReleaseView confirmCandidateLocked(String candidateHash, ConfirmRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            throw SkillPlatformRules.bad("请先主动勾选并确认候选摘要、证据、影响与目标实例");
        }
        if (!manifests.migrationAllowed()) throw SkillPlatformRules.conflict("迁移存在未解决冲突，已暂停切换");
        String key = request.idempotencyKey();
        if (key != null && !key.isBlank()) {
            var existing = store.releaseByIdempotency(key);
            if (existing != null) {
                if (!candidateHash.equals(existing.candidateHash())) {
                    throw SkillPlatformRules.conflict("确认标识已用于其他候选");
                }
                return existing;
            }
        }
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
        var active = manifests.activeManifest();
        if (active == null) throw SkillPlatformRules.conflict("缺少当前生效清单");
        long activeSeq = manifests.activeReleaseSeq();
        if (!active.contentHash().equals(candidate.baseHash()) || candidate.baseReleaseSeq() != activeSeq) {
            throw SkillPlatformRules.conflict("基线已变化，请重跑全量评测");
        }
        if (!bookkeepingReleaseAllowed()) {
            throw SkillPlatformRules.conflict("存在待核实或部分生效发布，已冻结普通发布与回滚");
        }
        // Recompile the same explicit diff from current objects: used binding/rule/prompt/tool
        // changes invalidate old evidence, unrelated drafts do not participate.
        if (!candidate.changes().has("rollbackTo")) {
            var compiled = compiler.compile(active, manifests.rawPrompt("business"), manifests.rawPrompt("chat"),
                    candidate.changes(), 0, "candidate", active.buildSha(), active.searchProvider(),
                    active.policy(), active.model());
            String currentDependency = compiled.dependencyHash();
            if (!compiled.manifest().contentHash().equals(candidate.manifest().contentHash())
                    || !currentDependency.equals(evaluation.dependencyHash(candidate))) {
                throw SkillPlatformRules.conflict("候选引用的规则、工具、提示词或模型参数已变化，旧证据已失效");
            }
            if (!compiled.blockers().isEmpty()) {
                throw SkillPlatformRules.conflict("候选配置无效：" + String.join("; ", compiled.blockers()));
            }
        }
        var readiness = evaluation.readiness(candidate);
        if (!readiness.ready()) {
            throw SkillPlatformRules.precondition("证据不足或已失效：" + String.join("; ", readiness.blockers()));
        }
        if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
        var status = runtime.status();
        if (status == null || !"active".equals(status.state()) || status.instances() == null || status.instances().isEmpty()) {
            throw SkillPlatformRules.conflict("目标实例未处于一致生效基线");
        }
        RuntimeManifest installedBaseline = null;
        if (activeSeq == 0) {
            try { installedBaseline = runtime.installation(); } catch (RuntimeException ignored) {}
        }
        var targets = new TreeSet<String>();
        for (var receipt : status.instances()) {
            if (!"active".equals(receipt.state()) || !(ReleaseTransitions.matches(active, receipt)
                    || (activeSeq == 0 && ReleaseTransitions.matches(installedBaseline, receipt)))) {
                throw SkillPlatformRules.conflict("目标实例摘要或构建与基线不一致: " + receipt.instanceId());
            }
            if (!targets.add(receipt.instanceId())) {
                throw SkillPlatformRules.conflict("目标实例重复: " + receipt.instanceId());
            }
        }
        if (!List.copyOf(targets).equals(runtime.instanceIds().stream().sorted().toList()))
            throw SkillPlatformRules.conflict("目标成员已变化，请重新核对并确认");
        if (request.targetIds() != null && !request.targetIds().isEmpty()
                && !new TreeSet<>(request.targetIds()).equals(targets)) {
            throw SkillPlatformRules.conflict("目标成员已变化，请重新核对并确认");
        }
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "rel-" + seq + "-" + candidateHash.substring(0, 8);
        var prompts = Map.of("business", manifests.promptForManifest(candidate.manifest(), "business"),
                "chat", manifests.promptForManifest(candidate.manifest(), "chat"));
        var committed = legacy.transaction(() -> {
            var releaseManifest = candidate.manifest().withRelease(seq, releaseId);
            manifests.storeManifestArtifacts(releaseManifest, prompts.get("business"), prompts.get("chat"));
            store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                    "prompts", prompts, "candidateHash", candidateHash, "baselineHash", active.contentHash(),
                    "dependencyHash", evaluation.dependencyHash(candidate))));
            long now = clock.getAsLong();
            var release = store.createRelease(releaseId, activeSeq, active.contentHash(), candidateHash,
                    releaseManifest.contentHash(), canonical(releaseManifest), "confirmed", null,
                    request.reason() == null ? "" : request.reason(), request.actor() == null ? "" : request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), key, candidateHash, List.copyOf(targets));
            if (release.seq() != seq) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
            store.setReleaseConfirmed(release.seq(), now);
            store.setSetting("platform_desired_manifest", canonical(releaseManifest));
            store.setSetting("platform_desired_release_seq", Long.toString(release.seq()));
            updateRawPrompts(candidate.changes(), prompts);
            projectConnections();
            store.addReleaseEvent(release.seq(), "confirmed", request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), request.reason(),
                    Map.of("candidateHash", candidateHash, "baselineHash", active.contentHash(),
                            "afterHash", releaseManifest.contentHash(),
                            "reportSetHash", RuntimeManifest.sha256(canonical(
                                    readiness.evidence().stream().map(EvidenceView::reportSeq).sorted().toList())),
                            "targets", List.copyOf(targets), "taskId", Objects.toString(readiness.taskId(), "")));
            transitions.pending(seq, List.copyOf(targets));
            return release;
        });
        notifier.notifySkillChanged("platform");
        refreshReceipts(committed.seq());
        return store.release(committed.seq());
    }

    private void updateRawPrompts(JsonNode changes, Map<String, String> prompts) {
        if (changes != null) {
            for (var prompt : changes.path("prompts")) {
                String scope = prompt.isObject() ? prompt.path("id").asText() : prompt.asText();
                if (Set.of("business", "chat").contains(scope)) {
                    int latest = manifests.latestPromptRevision(scope);
                    String value = latest > 0 ? store.promptValue(scope, latest) : null;
                    if (value == null) {
                        var candidate = store.promptCandidate(scope);
                        value = candidate == null ? manifests.rawPrompt(scope) : candidate.value();
                    }
                    store.setSetting("platform_" + scope + "_prompt_raw", value);
                    if (latest > 0) store.setSetting("platform_" + scope + "_active_revision", Integer.toString(latest));
                }
            }
        }
        store.setSetting("platform_business_prompt", prompts.get("business"));
        store.setSetting("platform_chat_prompt", prompts.get("chat"));
        store.setSetting("platform_business_prompt_raw", rawPromptFromEffective("business"));
        store.setSetting("platform_chat_prompt_raw", rawPromptFromEffective("chat"));
    }

    private String rawPromptFromEffective(String scope) {
        String raw = store.setting("platform_" + scope + "_prompt_raw", null);
        if (raw != null) return raw;
        int active = manifests.activePromptRevision(scope);
        String value = active > 0 ? store.promptValue(scope, active) : null;
        return value != null ? value : "";
    }

    boolean bookkeepingReleaseAllowed() {
        var releases = store.releases();
        if (releases.isEmpty()) return manifests.activeReleaseSeq() == 0;
        var latest = releases.getFirst();
        long active = manifests.activeReleaseSeq();
        var baseline = manifests.activeManifest();
        return latest.seq() == active && "active".equals(latest.status()) && baseline != null
                && latest.releaseId().equals(baseline.releaseId()) && latest.contentHash().equals(baseline.contentHash())
                && active == baseline.releaseSeq();
    }

    ReleaseView refreshReceipts(long seq) {
        synchronized (manifests) {
            return refreshReceiptsLocked(seq);
        }
    }

    private ReleaseView refreshReceiptsLocked(long seq) {
        var release = store.release(seq);
        if (release == null) return null;
        if (seq != store.latestReleaseSeq()) return release;
        if ("active".equals(release.status())) {
            var published = manifests.parseManifest(release.manifestJson());
            if (published == null || published.releaseSeq() != seq || !published.releaseId().equals(release.releaseId())
                    || !published.contentHash().equals(release.contentHash())) {
                throw SkillPlatformRules.conflict("已发布清单与发布记录不一致");
            }
            return legacy.transaction(() -> {
                var current = store.release(seq);
                if (store.latestReleaseSeq() != seq || !"active".equals(current.status())
                        || projection.matches(current, published)) return current;
                projection.activate(current, published);
                return store.release(seq);
            });
        }
        if (runtime == null) return release;
        var members = List.copyOf(runtime.instanceIds());
        var fixedTargets = release.targets().stream().map(TargetView::instanceId).toList();
        var status = runtime.status();
        var receipts = status == null || status.instances() == null ? List.<RuntimeManifestClient.Receipt>of() : status.instances();
        var anomalies = new ArrayList<String>();
        var byId = new LinkedHashMap<String, RuntimeManifestClient.Receipt>();
        for (var receipt : receipts) {
            if (byId.putIfAbsent(receipt.instanceId(), receipt) != null) {
                anomalies.add("duplicate_instance:" + receipt.instanceId());
                byId.remove(receipt.instanceId());
            }
            if (!fixedTargets.contains(receipt.instanceId())) {
                anomalies.add("unexpected_instance:" + receipt.instanceId());
            }
        }
        return legacy.transaction(() -> {
            var current = store.release(seq);
            if (store.latestReleaseSeq() != seq || "active".equals(current.status())) return current;
            var checked = transitions.pending(seq, members);
            var desired = checked.manifest();
            if (!current.targets().equals(release.targets())) throw SkillPlatformRules.conflict("目标已变化");
            int activeCount = 0;
            boolean allUnverified = true;
            boolean anyMismatch = false;
            var states = new LinkedHashMap<String, Object>();
            for (var target : fixedTargets) {
                var observation = ReleaseTransitions.observe(target, desired, byId.get(target), clock.getAsLong());
                String state = observation.state();
                if ("active".equals(state)) activeCount++;
                if ("mismatch".equals(state)) anyMismatch = true;
                if (!"unverified".equals(state)) allUnverified = false;
                states.put(target, state + (observation.reason().isBlank() ? "" : ":" + observation.reason()));
                store.saveTarget(seq, observation);
            }
            String nextStatus = ReleaseTransitions.next(current.status(), fixedTargets.size(), activeCount,
                    allUnverified, anyMismatch || !anomalies.isEmpty());
            boolean changed = !nextStatus.equals(release.status());
            if ("active".equals(nextStatus)) {
                projection.activate(release, desired);
            } else {
                store.updateReleaseStatus(seq, nextStatus, null);
                if (changed) {
                    store.addReleaseEvent(seq, "receipt_status", "", "", "", Map.of("status", nextStatus,
                            "targets", states, "anomalies", anomalies));
                }
            }
            if (!anomalies.isEmpty() && changed) {
                store.addReleaseEvent(seq, "anomaly", "", "", "", Map.of("anomalies", anomalies, "targets", states));
            }
            return store.release(seq);
        });
    }

    void projectConnections() { projection.projectConnections(); }

    ReleaseView retryRelease(long seq) {
        synchronized (manifests) {
            return retryReleaseLocked(seq);
        }
    }

    private ReleaseView retryReleaseLocked(long seq) {
        var release = store.release(seq);
        if (release == null) throw SkillPlatformRules.notFound("发布不存在");
        if ("active".equals(release.status())) return refreshReceiptsLocked(seq);
        if (store.latestReleaseSeq() != seq) throw SkillPlatformRules.conflict("只能重试当前期望发布");
        if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
        var targets = List.copyOf(runtime.instanceIds());
        legacy.transaction(() -> {
            projection.repairDesired(seq, targets);
            store.addReleaseEvent(seq, "retry", "", "", "", Map.of("releaseId", release.releaseId()));
            return null;
        });
        notifier.notifySkillChanged("platform");
        return refreshReceipts(seq);
    }

    ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
        synchronized (manifests) {
            return recoverReleaseLocked(failedSeq, request);
        }
    }

    private ReleaseView recoverReleaseLocked(long failedSeq, RecoverRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            throw SkillPlatformRules.bad("恢复前需要主动确认原因与前置检查");
        }
        if (request.reason() == null || request.reason().isBlank()) throw SkillPlatformRules.bad("恢复必须填写原因");
        var failed = store.release(failedSeq);
        if (failed == null) throw SkillPlatformRules.notFound("失败发布不存在");
        if (store.latestReleaseSeq() != failedSeq) throw SkillPlatformRules.conflict("只能恢复当前失败发布");
        boolean evidence = failed.targets().stream().anyMatch(t -> Set.of("mismatch", "active").contains(t.state()));
        if (!ReleaseTransitions.canRecover(failed.status(), evidence))
            throw SkillPlatformRules.conflict("当前发布状态或实例证据不允许恢复");
        if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
        var members = List.copyOf(runtime.instanceIds());
        var checked = legacy.transaction(() -> transitions.pending(failedSeq, members));
        var predecessor = checked.predecessor();
        long parentSeq = predecessor.releaseSeq();
        var blockers = candidates.rollbackCompatibility(predecessor, predecessor);
        if (!blockers.isEmpty()) throw SkillPlatformRules.conflict("前序依赖不可用：" + String.join("; ", blockers));
        var status = runtime.status();
        var receipts = status == null || status.instances() == null
                ? List.<RuntimeManifestClient.Receipt>of() : List.copyOf(status.instances());
        ReleaseTransitions.requireRecoverable(checked, receipts);
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "recover-" + failedSeq + "-" + predecessor.contentHash().substring(0, 8) + "-" + seq;
        var business = manifests.promptForManifest(predecessor, "business");
        var chat = manifests.promptForManifest(predecessor, "chat");
        String metaJson = store.setting("platform_release_meta_" + parentSeq, "");
        if (!metaJson.isBlank()) {
            try {
                var meta = JSON.readTree(metaJson).path("prompts");
                if (meta.hasNonNull("business")) business = meta.path("business").asText(business);
                if (meta.hasNonNull("chat")) chat = meta.path("chat").asText(chat);
            } catch (IOException ignored) {}
        }
        var businessPrompt = business;
        var chatPrompt = chat;
        var committed = legacy.transaction(() -> {
            var current = transitions.pending(failedSeq, members);
            if (!current.equals(checked)) throw SkillPlatformRules.conflict("恢复基线已变化");
            var recoveryManifest = predecessor.withRelease(seq, releaseId);
            manifests.storeManifestArtifacts(recoveryManifest, businessPrompt, chatPrompt);
            store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                    "prompts", Map.of("business", businessPrompt, "chat", chatPrompt),
                    "candidateHash", predecessor.contentHash(), "baselineHash", failed.contentHash(),
                    "dependencyHash", "", "recoveryOf", failedSeq, "predecessorSeq", parentSeq)));
            var targets = failed.targets().stream().map(TargetView::instanceId).toList();
            var created = store.createRelease(releaseId, failedSeq, failed.contentHash(), predecessor.contentHash(),
                    recoveryManifest.contentHash(), canonical(recoveryManifest), "recovering", parentSeq,
                    request.reason(), request.actor() == null ? "" : request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), null, null, targets);
            if (created.seq() != seq) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
            store.setSetting("platform_desired_manifest", canonical(recoveryManifest));
            store.setSetting("platform_desired_release_seq", Long.toString(created.seq()));
            store.setSetting("platform_business_prompt", businessPrompt);
            store.setSetting("platform_chat_prompt", chatPrompt);
            store.addReleaseEvent(created.seq(), "recovery_requested", request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), request.reason(),
                    Map.of("failedReleaseSeq", failedSeq, "predecessorSeq", parentSeq,
                            "beforeHash", failed.contentHash(), "afterHash", predecessor.contentHash(),
                            "targets", targets));
            transitions.pending(seq, targets);
            return created;
        });
        notifier.notifySkillChanged("platform");
        refreshReceipts(committed.seq());
        return store.release(committed.seq());
    }

    CandidateView createRollbackCandidate(long targetSeq) {
        var active = manifests.activeManifest();
        if (active == null) throw SkillPlatformRules.conflict("缺少当前生效清单");
        if (!bookkeepingReleaseAllowed()) throw SkillPlatformRules.conflict("存在未完成或部分生效发布，不能发起普通回滚");
        var latest = store.release(store.latestReleaseSeq());
        if (latest != null && !"active".equals(latest.status())) throw SkillPlatformRules.conflict("当前发布未全部生效");
        var target = store.release(targetSeq);
        if (target == null) throw SkillPlatformRules.notFound("历史版本不存在");
        var changes = JSON.createObjectNode().put("rollbackTo", targetSeq);
        return createCandidate(new ChangeRequest(manifests.activeReleaseSeq(), changes));
    }

    List<ReleaseView> releases() {
        var latestSeq = store.latestReleaseSeq();
        if (latestSeq > 0) {
            var latest = store.release(latestSeq);
            if (latest != null && !"active".equals(latest.status())) refreshReceipts(latestSeq);
        }
        return store.releases();
    }

    ReleaseView release(long seq) {
        var release = store.release(seq);
        if (release == null) throw SkillPlatformRules.notFound("发布不存在");
        if (!"active".equals(release.status())) release = refreshReceipts(seq);
        return release;
    }

    PlatformConfig runtimePlatformConfig() {
        var desired = manifests.desiredManifest();
        if (desired == null || !manifests.migrationAllowed()) return null;
        // The verified migration snapshot precedes release 1. Never signal a legacy fallback.
        boolean initial = desired.releaseSeq() == 0 && manifests.activeReleaseSeq() == 0;
        var release = initial ? null : store.release(desired.releaseSeq());
        if (!initial && release == null) return null;
        if (!initial && !"active".equals(release.status())) {
            if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
            var members = List.copyOf(runtime.instanceIds());
            var checked = legacy.transaction(() -> transitions.pending(desired.releaseSeq(), members));
            if (!checked.projected() || !checked.manifest().equals(desired))
                throw SkillPlatformRules.conflict("期望清单尚未完成投影");
        }
        var accepted = new ArrayList<String>();
        if (!initial && release.baseHash() != null && !release.baseHash().isBlank()) accepted.add(release.baseHash());
        if (!accepted.contains(desired.contentHash())) accepted.add(desired.contentHash());
        var revoked = new ArrayList<String>();
        var sourceRevisions = new LinkedHashMap<String, Long>();
        for (var source : desired.sources()) sourceRevisions.put(source.id(), source.revision());
        for (var source : desired.chatSources()) sourceRevisions.put(source.id(), source.revision());
        for (var connection : store.connections()) {
            if (connection.revoked()) revoked.add(connection.id());
            if (!sourceRevisions.containsKey(connection.id())) {
                sourceRevisions.put(connection.id(), (long) connection.revision());
            }
        }
        var toolRevisions = new LinkedHashMap<String, Long>();
        for (var skill : desired.skills()) {
            for (var binding : skill.bindings()) toolRevisions.put(binding.key(), binding.toolRevision());
        }
        return new PlatformConfig(initial ? "initial" : release.releaseId(), desired.releaseSeq(), desired.contentHash(),
                initial || release.parentSeq() == null ? "" : store.release(release.parentSeq()) == null ? ""
                        : store.release(release.parentSeq()).releaseId(),
                accepted, manifests.promptForManifest(desired, "business"), manifests.promptForManifest(desired, "chat"),
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked, toolRevisions, sourceRevisions);
    }
}
