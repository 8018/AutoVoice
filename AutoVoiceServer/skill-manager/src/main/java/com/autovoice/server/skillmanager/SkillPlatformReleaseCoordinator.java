package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Candidate creation, release confirmation, receipt verification, retry, failure recovery,
 * rollback and explicit projection repair. ReleaseQueries owns all read endpoints.
 */
final class SkillPlatformReleaseCoordinator {
    private final ReleaseQueries queries;
    private final ReleaseObservation observation;
    private final ReleaseWriter writer;
    private final ReleaseProjection projection;
    private final ReleaseTransitions transitions;
    private final SkillCandidates candidates;
    private final PlatformManifests manifests;
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillPlatformEvaluation evaluation;
    private final RuntimeManifestClient runtime;
    private final SkillWebhookNotifier notifier;
    private final LongSupplier clock;

    SkillPlatformReleaseCoordinator(PlatformManifests manifests, SqliteSkillStore legacy,
                                    SkillPlatformStore store, SkillManifestCompiler compiler,
                                    SkillPlatformEvaluation evaluation, RuntimeManifestClient runtime,
                                    SkillWebhookNotifier notifier, LongSupplier clock, ReleaseQueries queries) {
        this.queries = queries;
        this.manifests = manifests;
        this.legacy = legacy;
        observation = queries.observation(ReleaseSnapshots.view(store));
        transitions = observation.transitions();
        projection = new ReleaseProjection(store, manifests, legacy, clock);
        this.store = store;
        writer = new ReleaseWriter(store);
        this.evaluation = evaluation;
        this.runtime = runtime;
        this.notifier = notifier;
        this.clock = clock;
        candidates = new SkillCandidates(manifests, store, compiler, evaluation, clock);
    }

    CandidateView createCandidate(ChangeRequest request) {
        // Alignment may contact the gateway. Serialize only its validated write.
        manifests.alignInitialBaselineBuild();
        return legacy.serializedTransaction(() -> candidates.createCandidate(request));
    }

    CandidateView candidateView(String hash) { return candidates.candidateView(hash); }
    CandidateView candidateView(Candidate candidate) { return candidates.candidateView(candidate); }
    List<CandidateView> candidates() { return candidates.candidates(); }

    // ---------- confirmation / release / recovery ----------

    // A binary update changes the attested digest even if all published inputs are identical.
    // Keep the old release immutable and require the normal per-instance receipt for the new one.
    ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        var active = manifests.activeManifest();
        var prior = store.release(seq);
        if (!manifests.migrationAllowed() || runtime == null || seq <= 0 || prior == null || !"active".equals(prior.status())
                || store.latestReleaseSeq() != seq || manifests.activeReleaseSeq() != seq || active == null
                || !active.contentHash().equals(prior.contentHash())
                || !observation.evidence().matches(prior, active) || queries.runtimePlatformConfig() == null) {
            throw SkillPlatformRules.conflict("必须先核对当前生效版本");
        }
        var targets = prior.targets().stream().map(TargetView::instanceId).sorted().toList();
        var before = legacy.transaction(() -> observation.baseline(prior));
        var health = queries.release(seq).liveHealth();
        if (health == null || health.availableBuild().isEmpty() || !health.availableBuild().equals(expectedBuild))
            throw SkillPlatformRules.conflict("所有目标实例必须使用同一新构建，且保留原发布内容");
        var next = seq + 1;
        var id = "build-" + next + "-" + expectedBuild.substring(0, 8);
        var business = manifests.promptForManifest(active, "business");
        var chat = manifests.promptForManifest(active, "chat");
        var manifest = ReleaseBuildEvidence.onBuild(active, expectedBuild, business, chat).withRelease(next, id);
        legacy.serializedTransaction(() -> {
            if (!observation.publishable(seq) || !before.equals(observation.baseline(store.release(seq)))
                    || !active.equals(manifests.activeManifest())
                    || new PublishedConnections(ReleaseSnapshots.view(store)).revoked(active))
                throw SkillPlatformRules.conflict("发布基线已变化或凭据已撤销，请重新核对");
            manifests.storeManifestArtifacts(manifest, business, chat);
            projection.pinPrompts(manifest, active, null);
            String reason = "更新网关构建，保留已发布技能及工具";
            var release = writer.create(manifest, seq, active.contentHash(), manifest.contentHash(),
                    "confirmed", null, reason, actor,
                    SkillPlatformRules.safeSession(session), null, null, targets);
            if (release.seq() != next) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
            store.setReleaseConfirmed(next, clock.getAsLong());
            store.setSetting("platform_desired_manifest", canonical(manifest));
            store.setSetting("platform_desired_release_seq", Long.toString(next));
            projection.projectConnections(manifest);
            store.addReleaseEvent(next, "build_confirmed", actor, SkillPlatformRules.safeSession(session), reason,
                    Map.of("oldBuild", active.buildSha(), "newBuild", expectedBuild, "targets", targets));
            transitions.pending(next, targets);
            return null;
        });
        notifier.notifySkillChanged("platform");
        return refreshReceipts(next);
    }

    private record Confirmation(Candidate candidate, RuntimeManifest active, RuntimeManifest parent,
                                Authorization authorization, Map<String, Long> watermarks, List<String> members) {}
    private record Submission(ReleaseView release, boolean created) {}

    private ReleaseView submitted(String hash, String key) {
        if (key == null || key.isBlank()) return null;
        var existing = store.releaseByIdempotency(key);
        if (existing != null && !hash.equals(existing.candidateHash()))
            throw SkillPlatformRules.conflict("确认标识已用于其他候选");
        return existing;
    }

    ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed()))
            throw SkillPlatformRules.bad("请先主动勾选并确认候选摘要、证据、影响与目标实例");
        String key = request.idempotencyKey();
        var plan = legacy.transaction(() -> {
            if (!manifests.migrationAllowed()) throw SkillPlatformRules.conflict("迁移存在未解决冲突，已暂停切换");
            return submitted(candidateHash, key) == null ? prepareConfirmation(candidateHash) : null;
        });
        if (plan == null) return submitted(candidateHash, key);
        var status = runtime.status();
        var result = legacy.serializedTransaction(() -> {
            // A competing request may have committed this key while the poll was in flight.
            var existing = submitted(candidateHash, key);
            if (existing != null) return new Submission(existing, false);
            return new Submission(commitConfirmation(candidateHash, request, plan, status), true);
        });
        if (!result.created()) return result.release();
        notifier.notifySkillChanged("platform");
        return refreshReceipts(result.release().seq());
    }

    private Confirmation prepareConfirmation(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
        var active = manifests.activeManifest();
        if (active == null) throw SkillPlatformRules.conflict("缺少当前生效清单");
        long activeSeq = manifests.activeReleaseSeq();
        if (!active.contentHash().equals(candidate.baseHash()) || candidate.baseReleaseSeq() != activeSeq) {
            throw SkillPlatformRules.conflict("基线已变化，请重跑全量评测");
        }
        if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
        return new Confirmation(candidate, active, confirmationParent(active, candidate), authorize(candidate, active),
                store.revocationWatermarks(), runtime.instanceIds().stream().sorted().toList());
    }

    private ReleaseView commitConfirmation(String candidateHash, ConfirmRequest request,
                                           Confirmation plan, RuntimeManifestClient.Status status) {
        var candidate = plan.candidate();
        var active = plan.active();
        var activeSeq = active.releaseSeq();
        var parent = plan.parent();
        var authorization = plan.authorization();
        var readiness = authorization.readiness();
        var watermarks = plan.watermarks();
        var key = request.idempotencyKey();
        var connections = new PublishedConnections(ReleaseSnapshots.view(store));
        boolean replacing = connections.revoked(active);
        if (status == null || !(replacing ? "pending" : "active").equals(status.state())
                || status.instances() == null || status.instances().isEmpty()) {
            throw SkillPlatformRules.conflict("目标实例未处于一致生效基线");
        }
        var baseline = replacing ? new ReleaseBuildEvidence(ReleaseSnapshots.view(store)).recoveryBaseline(parent, candidate.manifest().buildSha()) : active;
        var targets = new TreeSet<String>();
        for (var receipt : status.instances()) {
            boolean valid = replacing
                    ? "pending".equals(receipt.state()) && "credential_revoked".equals(receipt.reason())
                        && ReleaseTransitions.matches(baseline, receipt)
                    : "active".equals(receipt.state()) && ReleaseTransitions.matches(active, receipt);
            if (!valid || receipt.snapshotVersion() < 1) {
                throw SkillPlatformRules.conflict("目标实例摘要或构建与基线不一致: " + receipt.instanceId());
            }
            if (!targets.add(receipt.instanceId())) {
                throw SkillPlatformRules.conflict("目标实例重复: " + receipt.instanceId());
            }
        }
        if (activeSeq > 0 && !List.copyOf(targets).equals(store.release(activeSeq).targets().stream()
                .map(TargetView::instanceId).sorted().toList()))
            throw SkillPlatformRules.conflict("生效实例集合已变化，请先核对目标成员");
        if (!List.copyOf(targets).equals(plan.members()))
            throw SkillPlatformRules.conflict("目标成员已变化，请重新核对并确认");
        if (request.targetIds() != null && !request.targetIds().isEmpty()
                && !request.targetIds().stream().sorted().toList().equals(List.copyOf(targets))) {
            throw SkillPlatformRules.conflict("目标成员已变化，请重新核对并确认");
        }
        long seq = parent.releaseSeq() + 1;
        String releaseId = "rel-" + seq + "-" + candidateHash.substring(0, 8) + "-v2";
        // No network calls in this transaction. Re-read every mutable input after the receipt wait.
        if (!manifests.migrationAllowed() || !parent.equals(confirmationParent(active, candidate))
                || !active.equals(manifests.activeManifest())
                || !List.copyOf(targets).equals(runtime.instanceIds().stream().sorted().toList())
                || !watermarks.equals(store.revocationWatermarks())
                || !candidate.equals(store.candidate(candidateHash))
                || !authorization.equals(authorize(candidate, active)))
            throw SkillPlatformRules.conflict("基线、候选或评测批次已变化，请重新核对");
        var prompts = Map.of("business", manifests.promptForManifest(candidate.manifest(), "business"),
                "chat", manifests.promptForManifest(candidate.manifest(), "chat"));
        var releaseManifest = candidate.manifest().withRelease(seq, releaseId);
        if (connections.revoked(releaseManifest) || connections.revoked(active) != replacing)
            throw SkillPlatformRules.conflict("连接凭据已撤销，请重新确认候选");
        manifests.storeManifestArtifacts(releaseManifest, prompts.get("business"), prompts.get("chat"));
        var confirmation = Map.of("candidateHash", candidateHash, "baselineHash", active.contentHash(),
                "afterHash", releaseManifest.contentHash(),
                "reportSetHash", hash(readiness.evidence().stream().map(EvidenceView::reportSeq).sorted().toList()),
                "targets", List.copyOf(targets), "taskId", Objects.toString(readiness.taskId(), ""));
        var metadata = new LinkedHashMap<String, Object>(Map.of(
                "prompts", prompts, "candidateHash", candidateHash, "baselineHash", active.contentHash(),
                "dependencyHash", evaluation.dependencyHash(candidate)));
        if (parent.releaseSeq() != activeSeq) metadata.put("replacementDependency", candidate.dependency());
        long now = clock.getAsLong();
        metadata.put("confirmationV1", Map.of("data", StudioEvidence.copy(confirmation), "confirmedAt", now,
                "parentId", parent.releaseId(), "parentSeq", parent.releaseSeq(), "baseSeq", activeSeq,
                "replacing", replacing));
        store.setSetting("platform_release_meta_" + seq, canonical(metadata));
        var release = writer.create(releaseManifest, parent.releaseSeq(), parent.contentHash(), candidateHash,
                "confirmed", null,
                request.reason() == null ? "" : request.reason(), request.actor() == null ? "" : request.actor(),
                SkillPlatformRules.safeSession(request.sessionId()), key, candidateHash, List.copyOf(targets));
        if (release.seq() != seq) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
        store.setReleaseConfirmed(release.seq(), now);
        store.setSetting("platform_desired_manifest", canonical(releaseManifest));
        store.setSetting("platform_desired_release_seq", Long.toString(release.seq()));
        projection.pinPrompts(releaseManifest, active, candidate);
        projection.projectConnections(releaseManifest);
        store.addReleaseEvent(release.seq(), "confirmed", request.actor(),
                SkillPlatformRules.safeSession(request.sessionId()), request.reason(), confirmation);
        if (replacing) store.addReleaseEvent(seq, "credential_recovery", request.actor(),
                SkillPlatformRules.safeSession(request.sessionId()), request.reason(),
                Map.of("oldBuild", active.buildSha(), "newBuild", baseline.buildSha(),
                        "originalHash", active.contentHash(), "degradedHash", baseline.contentHash(),
                        "parentSeq", parent.releaseSeq(), "parentHash", parent.contentHash(), "baseSeq", activeSeq,
                        "revocations", watermarks, "targets", List.copyOf(targets), "taskId", readiness.taskId()));
        if (parent.releaseSeq() != activeSeq) {
            store.updateReleaseStatus(parent.releaseSeq(), "superseded", null);
            store.addReleaseEvent(parent.releaseSeq(), "superseded", request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), request.reason(),
                    Map.of("releaseId", releaseId, "releaseSeq", seq, "candidateHash", candidateHash));
        }
        transitions.pending(seq, List.copyOf(targets));
        return release;
    }

    private RuntimeManifest confirmationParent(RuntimeManifest active, Candidate candidate) {
        if (observation.publishable(active.releaseSeq())) return active;
        if (candidate.changes().has("recoveryBuild") && store.latestReleaseSeq() > active.releaseSeq()
                && active.releaseSeq() > 0) {
            var original = store.release(active.releaseSeq());
            if (original == null) throw SkillPlatformRules.conflict("缺少生效发布记录");
            var targets = original.targets().stream().map(TargetView::instanceId).toList();
            var checked = transitions.pending(store.latestReleaseSeq(), targets);
            if (transitions.replaceable(active, checked.release(), checked.manifest())
                    && checked.manifest().buildSha().equals(candidate.manifest().buildSha()))
                return checked.manifest();
        }
        throw SkillPlatformRules.conflict("存在待核实或部分生效发布，已冻结普通发布与回滚");
    }

    private record Authorization(Readiness readiness, List<TaskView> batches) {}

    private Authorization authorize(Candidate candidate, RuntimeManifest active) {
        // Recompile the same explicit diff from current objects: used binding/rule/prompt/tool
        // changes invalidate old evidence, unrelated drafts do not participate.
        if (!candidate.changes().has("rollbackTo")) {
            var compiled = candidates.compile(active, candidate.changes());
            String currentDependency = compiled.dependencyHash();
            if (!compiled.manifest().contentHash().equals(candidate.manifest().contentHash())
                    || !currentDependency.equals(evaluation.dependencyHash(candidate))) {
                throw SkillPlatformRules.conflict("候选引用的规则、工具、提示词或模型参数已变化，旧证据已失效");
            }
            if (!compiled.blockers().isEmpty()) {
                throw SkillPlatformRules.conflict("候选配置无效：" + String.join("; ", compiled.blockers()));
            }
        }
        if (candidate.changes().has("rollbackTo")
                && (!candidates.rollbackCompatibility(candidate.manifest(), active).isEmpty()
                    || !candidate.dependency().path("connectionFingerprints").equals(JSON.valueToTree(
                            new PublishedConnections(ReleaseSnapshots.view(store)).candidateFingerprints(candidate.manifest())))))
            throw SkillPlatformRules.conflict("回滚目标已不兼容，请重新核对");
        var readiness = evaluation.readiness(candidate);
        if (!readiness.ready()) {
            throw SkillPlatformRules.precondition("证据不足或已失效：" + String.join("; ", readiness.blockers()));
        }
        var batches = readiness.evidence().stream().map(EvidenceView::taskId)
                .distinct().sorted().map(store::task).toList();
        return new Authorization(readiness, batches);
    }

    boolean bookkeepingReleaseAllowed() {
        return legacy.transaction(() -> observation.publishable(store.latestReleaseSeq()));
    }

    ReleaseView refreshReceipts(long seq) {
        var before = legacy.transaction(() -> {
            var row = store.release(seq);
            return row == null || seq != store.latestReleaseSeq() ? null : observation.baseline(row);
        });
        if (before == null) return store.release(seq);
        if ("active".equals(before.row().status())) return queries.release(seq);
        if (runtime == null) return before.row();
        var status = runtime.status();
        return legacy.serializedTransaction(() -> refreshReceiptsLocked(seq, before, status));
    }

    private ReleaseView refreshReceiptsLocked(long seq, ReleaseObservation.Baseline before,
                                               RuntimeManifestClient.Status status) {
        var current = store.release(seq);
        if (store.latestReleaseSeq() != seq) return current;
        if ("active".equals(current.status()) || !before.equals(observation.baseline(current)))
            return queries.reconcile(observation, before, current, null);
        var members = before.members();
        var checked = transitions.pending(seq, members);
        var desired = checked.manifest();
        var health = ReleaseTransitions.health(current, desired, members, status, clock.getAsLong());
        store.releaseStore().advanceReceiptVersion(seq);
        var anomalies = health.anomalies();
        var states = new LinkedHashMap<String, Object>();
        for (var observation : health.targets()) {
            states.put(observation.instanceId(), observation.state()
                    + (observation.reason().isBlank() ? "" : ":" + observation.reason()));
            store.saveTarget(seq, observation);
        }
        String nextStatus = "recovering".equals(current.status()) && !"active".equals(health.state())
                ? current.status() : health.state();
        boolean changed = !nextStatus.equals(current.status());
        if ("active".equals(nextStatus)) {
            projection.activate(current, desired);
        } else {
            store.updateReleaseStatus(seq, nextStatus, null);
            if (changed) {
                store.addReleaseEvent(seq, "receipt_status", "", "", "", Map.of("status", nextStatus,
                        "targets", states, "anomalies", anomalies));
            }
        }
        var last = current.events().stream().filter(e -> "anomaly".equals(e.type()))
                .reduce((first, second) -> second);
        if (last.map(e -> !e.data().path("anomalies").equals(JSON.valueToTree(anomalies)))
                .orElse(!anomalies.isEmpty())) {
            store.addReleaseEvent(seq, "anomaly", "", "", "", Map.of("anomalies", anomalies, "targets", states));
        }
        return observation.observe(store.release(seq), members, health);
    }

    ReleaseView retryRelease(long seq) {
        boolean notify = legacy.serializedTransaction(() -> retryReleaseLocked(seq));
        if (!notify) return queries.release(seq);
        notifier.notifySkillChanged("platform");
        return refreshReceipts(seq);
    }

    private boolean retryReleaseLocked(long seq) {
        var release = store.release(seq);
        if (release == null) throw SkillPlatformRules.notFound("发布不存在");
        if ("active".equals(release.status())) {
            var desired = transitions.activation(release);
            if (!observation.evidence().matches(release, desired)) projection.activate(release, desired);
            else {
                projection.repairPrompts(desired);
                projection.projectConnections(desired);
            }
            if (!observation.publishable(seq)) throw SkillPlatformRules.conflict("发布证据不完整");
            return false;
        }
        if (store.latestReleaseSeq() != seq) throw SkillPlatformRules.conflict("只能重试当前期望发布");
        if (runtime == null) throw SkillPlatformRules.conflict("无法核实目标实例");
        projection.repairDesired(seq, List.copyOf(runtime.instanceIds()));
        store.addReleaseEvent(seq, "retry", "", "", "", Map.of("releaseId", release.releaseId()));
        return true;
    }

    ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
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
        record Recovery(ReleaseObservation.Baseline before, ReleaseTransitions.Checked checked) {}
        var plan = legacy.transaction(() -> {
            var before = observation.baseline(failed);
            return new Recovery(before, transitions.pending(failedSeq, before.members()));
        });
        var before = plan.before();
        var checked = plan.checked();
        var members = before.members();
        var predecessor = checked.predecessor();
        long parentSeq = predecessor.releaseSeq();
        var blockers = candidates.rollbackCompatibility(predecessor, predecessor);
        if (!blockers.isEmpty()) throw SkillPlatformRules.conflict("前序依赖不可用：" + String.join("; ", blockers));
        var status = runtime.status();
        var receipts = status == null || status.instances() == null
                ? List.<RuntimeManifestClient.Receipt>of() : List.copyOf(status.instances());

        long seq = failedSeq + 1;
        String releaseId = "recover-" + failedSeq + "-" + predecessor.contentHash().substring(0, 8) + "-" + seq;
        var businessPrompt = manifests.publishedPrompt(predecessor, "business").effective();
        var chatPrompt = manifests.publishedPrompt(predecessor, "chat").effective();
        var committed = legacy.serializedTransaction(() -> {
            var current = transitions.pending(failedSeq, members);
            if (!current.equals(checked) || !before.equals(observation.baseline(current.release()))
                    || !candidates.rollbackCompatibility(predecessor, predecessor).isEmpty())
                throw SkillPlatformRules.conflict("恢复基线已变化");
            transitions.requireRecoverable(current, receipts);
            if (new PublishedConnections(ReleaseSnapshots.view(store)).revoked(predecessor))
                throw SkillPlatformRules.conflict("前序连接凭据已撤销");
            var recoveryManifest = predecessor.withRelease(seq, releaseId);
            manifests.storeManifestArtifacts(recoveryManifest, businessPrompt, chatPrompt);
            store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                    "prompts", Map.of("business", businessPrompt, "chat", chatPrompt),
                    "candidateHash", predecessor.contentHash(), "baselineHash", failed.contentHash(),
                    "dependencyHash", "", "recoveryOf", failedSeq, "predecessorSeq", parentSeq)));
            var targets = failed.targets().stream().map(TargetView::instanceId).toList();
            var created = writer.create(recoveryManifest, failedSeq, failed.contentHash(), predecessor.contentHash(),
                    "recovering", parentSeq,
                    request.reason(), request.actor() == null ? "" : request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), null, null, targets);
            if (created.seq() != seq) throw SkillPlatformRules.conflict("发布序号变化，请重新核对");
            store.setSetting("platform_desired_manifest", canonical(recoveryManifest));
            store.setSetting("platform_desired_release_seq", Long.toString(created.seq()));
            projection.pinPrompts(recoveryManifest, predecessor, null);
            projection.projectConnections(recoveryManifest);
            store.addReleaseEvent(created.seq(), "recovery_requested", request.actor(),
                    SkillPlatformRules.safeSession(request.sessionId()), request.reason(),
                    Map.of("failedReleaseSeq", failedSeq, "predecessorSeq", parentSeq,
                            "beforeHash", failed.contentHash(), "afterHash", predecessor.contentHash(),
                            "targets", targets));
            transitions.pending(seq, targets);
            return created;
        });
        notifier.notifySkillChanged("platform");
        return refreshReceipts(committed.seq());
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
}
