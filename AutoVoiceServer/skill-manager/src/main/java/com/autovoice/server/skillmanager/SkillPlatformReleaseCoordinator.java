package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Candidate creation, release confirmation, receipt verification, retry, failure recovery,
 * rollback, and runtime platform config projection.
 */
final class SkillPlatformReleaseCoordinator {
    private final SkillPlatformService facade;
    private final SqliteSkillStore legacy;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformEvaluation evaluation;
    private final RuntimeManifestClient runtime;
    private final SkillWebhookNotifier notifier;
    private final LongSupplier clock;

    SkillPlatformReleaseCoordinator(SkillPlatformService facade, SqliteSkillStore legacy,
                                    SkillPlatformStore store, SkillManifestCompiler compiler,
                                    SkillPlatformEvaluation evaluation, RuntimeManifestClient runtime,
                                    SkillWebhookNotifier notifier, LongSupplier clock) {
        this.facade = facade;
        this.legacy = legacy;
        this.store = store;
        this.compiler = compiler;
        this.evaluation = evaluation;
        this.runtime = runtime;
        this.notifier = notifier;
        this.clock = clock;
    }

    // ---------- candidates ----------

    CandidateView createCandidate(ChangeRequest request) {
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停切换");
        var active = facade.activeManifest();
        if (active == null) throw SkillPlatformService.conflict("缺少当前生效清单");
        long baseSeq = facade.activeReleaseSeq();
        if (request == null || request.changes() == null || !request.changes().isObject()) {
            throw SkillPlatformService.bad("缺少候选变更");
        }
        if (request.baseReleaseSeq() != null && request.baseReleaseSeq() != baseSeq) {
            throw SkillPlatformService.conflict("基线已变化，请基于最新生效版本重新建立候选");
        }
        JsonNode changes = normalizeChanges(request.changes());
        RuntimeManifest candidateManifest;
        String businessPrompt;
        String chatPrompt;
        JsonNode dependency;
        List<String> blockers;
        if (changes.has("rollbackTo")) {
            long targetSeq = changes.path("rollbackTo").asLong(-1);
            var target = store.release(targetSeq);
            if (target == null) throw SkillPlatformService.bad("回滚目标不存在");
            var targetManifest = facade.parseManifest(target.manifestJson());
            if (targetManifest == null) throw SkillPlatformService.conflict("回滚目标清单不可用");
            blockers = rollbackCompatibility(targetManifest, active);
            String rawB = facade.rawPrompt("business");
            String rawC = facade.rawPrompt("chat");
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
            String rawB = facade.rawPrompt("business");
            String rawC = facade.rawPrompt("chat");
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
        facade.storeManifestArtifacts(candidateManifest, businessPrompt, chatPrompt);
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
                String action = "update";
                String id = value;
                int colon = value.indexOf(':');
                if (colon > 0) {
                    action = value.substring(0, colon);
                    id = value.substring(colon + 1);
                }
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
            if (!Set.of("skills", "prompts", "connections", "tools", "rollbackTo", "initial").contains(name)) {
                out.set(name, raw.get(name).deepCopy());
            }
        });
        return out;
    }

    private List<String> rollbackCompatibility(RuntimeManifest target, RuntimeManifest current) {
        var blockers = new ArrayList<String>();
        if (current != null && !Objects.equals(target.buildSha(), current.buildSha())) {
            blockers.add("build_incompatible");
        }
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

    CandidateView candidateView(String candidateHash) {
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformService.notFound("候选不存在");
        return candidateView(candidate);
    }

    CandidateView candidateView(Candidate candidate) {
        var readiness = evaluation.readiness(candidate);
        var routeSummary = new LinkedHashMap<String, Object>();
        for (var route : candidate.manifest().routes()) {
            routeSummary.put(route.range(), Map.of("skillId", route.skillId(), "revision", route.skillRevision()));
        }
        return new CandidateView(candidate, evaluation.dependencyHash(candidate), readiness, routeSummary);
    }

    List<CandidateView> candidates() {
        var list = new ArrayList<CandidateView>();
        for (var c : store.candidates()) list.add(candidateView(c));
        return list;
    }

    // ---------- confirmation / release / recovery ----------

    // A binary update changes the attested digest even if all published inputs are identical.
    // Keep the old release immutable and require the normal per-instance receipt for the new one.
    ReleaseView confirmBuild(long seq, String expectedBuild, String actor, String session) {
        var active = facade.activeManifest();
        var prior = store.release(seq);
        if (!facade.migrationAllowed() || runtime == null || seq <= 0 || prior == null || !"active".equals(prior.status())
                || store.latestReleaseSeq() != seq || facade.activeReleaseSeq() != seq || active == null
                || !active.contentHash().equals(prior.contentHash())
                || !active.contentHash().equals(facade.desiredManifest().contentHash())) {
            throw SkillPlatformService.conflict("必须先核对当前生效版本");
        }
        var installed = runtime.installation();
        var targets = prior.targets().stream().map(TargetView::instanceId).toList();
        if (targets.size() != 1 || !targets.equals(runtime.instanceIds()) || installed == null
                || !targets.contains(installed.instanceId()) || !Objects.equals(expectedBuild, installed.buildSha())
                || !SkillPlatformService.sameReleaseNewBuild(active, installed)) {
            throw SkillPlatformService.conflict("仅允许同一实例、同一发布内容的网关构建更新");
        }
        var next = seq + 1;
        var id = "build-" + next + "-" + expectedBuild.substring(0, 8);
        var manifest = installed.withRelease(next, id);
        var business = facade.promptForManifest(active, "business");
        var chat = facade.promptForManifest(active, "chat");
        facade.storeManifestArtifacts(manifest, business, chat);
        String reason = "更新网关构建，保留已发布技能及工具";
        var release = store.createRelease(id, seq, active.contentHash(), manifest.contentHash(),
                manifest.contentHash(), canonical(manifest), "confirmed", null, reason, actor,
                SkillPlatformService.safeSession(session), null, null, targets);
        if (release.seq() != next) throw SkillPlatformService.conflict("发布序号变化，请重新核对");
        store.setReleaseConfirmed(next, clock.getAsLong());
        store.setSetting("platform_desired_manifest", canonical(manifest));
        store.setSetting("platform_desired_release_seq", Long.toString(next));
        store.addReleaseEvent(next, "build_confirmed", actor, SkillPlatformService.safeSession(session), reason,
                Map.of("oldBuild", active.buildSha(), "newBuild", expectedBuild, "targets", targets));
        notifier.notifySkillChanged("platform");
        return refreshReceipts(next);
    }

    ReleaseView confirmCandidate(String candidateHash, ConfirmRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            throw SkillPlatformService.bad("请先主动勾选并确认候选摘要、证据、影响与目标实例");
        }
        if (!facade.migrationAllowed()) throw SkillPlatformService.conflict("迁移存在未解决冲突，已暂停切换");
        String key = request.idempotencyKey();
        if (key != null && !key.isBlank()) {
            var existing = store.releaseByIdempotency(key);
            if (existing != null) {
                if (!candidateHash.equals(existing.candidateHash())) {
                    throw SkillPlatformService.conflict("确认标识已用于其他候选");
                }
                return existing;
            }
        }
        var candidate = store.candidate(candidateHash);
        if (candidate == null) throw SkillPlatformService.notFound("候选不存在");
        var active = facade.activeManifest();
        if (active == null) throw SkillPlatformService.conflict("缺少当前生效清单");
        long activeSeq = facade.activeReleaseSeq();
        if (!active.contentHash().equals(candidate.baseHash()) || candidate.baseReleaseSeq() != activeSeq) {
            throw SkillPlatformService.conflict("基线已变化，请重跑全量评测");
        }
        if (!bookkeepingReleaseAllowed()) {
            throw SkillPlatformService.conflict("存在待核实或部分生效发布，已冻结普通发布与回滚");
        }
        // Recompile the same explicit diff from current objects: used binding/rule/prompt/tool
        // changes invalidate old evidence, unrelated drafts do not participate.
        if (!candidate.changes().has("rollbackTo")) {
            var compiled = compiler.compile(active, facade.rawPrompt("business"), facade.rawPrompt("chat"),
                    candidate.changes(), 0, "candidate", active.buildSha(), active.searchProvider(),
                    active.policy(), active.model());
            String currentDependency = compiled.dependencyHash();
            if (!compiled.manifest().contentHash().equals(candidate.manifest().contentHash())
                    || !currentDependency.equals(evaluation.dependencyHash(candidate))) {
                throw SkillPlatformService.conflict("候选引用的规则、工具、提示词或模型参数已变化，旧证据已失效");
            }
            if (!compiled.blockers().isEmpty()) {
                throw SkillPlatformService.conflict("候选配置无效：" + String.join("; ", compiled.blockers()));
            }
        }
        var readiness = evaluation.readiness(candidate);
        if (!readiness.ready()) {
            throw SkillPlatformService.precondition("证据不足或已失效：" + String.join("; ", readiness.blockers()));
        }
        if (runtime == null) throw SkillPlatformService.conflict("无法核实目标实例");
        var status = runtime.status();
        if (!"active".equals(status.state()) || status.instances().isEmpty()) {
            throw SkillPlatformService.conflict("目标实例未处于一致生效基线");
        }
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
            if (!"active".equals(receipt.state()) || !hashMatch || !buildMatch) {
                throw SkillPlatformService.conflict("目标实例摘要或构建与基线不一致: " + receipt.instanceId());
            }
            if (!targets.add(receipt.instanceId())) {
                throw SkillPlatformService.conflict("目标实例重复: " + receipt.instanceId());
            }
        }
        if (request.targetIds() != null && !request.targetIds().isEmpty()
                && !new TreeSet<>(request.targetIds()).equals(targets)) {
            throw SkillPlatformService.conflict("目标成员已变化，请重新核对并确认");
        }
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "rel-" + seq + "-" + candidateHash.substring(0, 8);
        var releaseManifest = candidate.manifest().withRelease(seq, releaseId);
        var prompts = Map.of("business", facade.promptForManifest(candidate.manifest(), "business"),
                "chat", facade.promptForManifest(candidate.manifest(), "chat"));
        facade.storeManifestArtifacts(releaseManifest, prompts.get("business"), prompts.get("chat"));
        store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                "prompts", prompts, "candidateHash", candidateHash, "baselineHash", active.contentHash(),
                "dependencyHash", evaluation.dependencyHash(candidate))));
        long now = clock.getAsLong();
        var release = store.createRelease(releaseId, activeSeq, active.contentHash(), candidateHash,
                releaseManifest.contentHash(), canonical(releaseManifest), "confirmed", null,
                request.reason() == null ? "" : request.reason(), request.actor() == null ? "" : request.actor(),
                SkillPlatformService.safeSession(request.sessionId()), key, candidateHash, List.copyOf(targets));
        if (release.seq() != seq) {
            releaseManifest = releaseManifest.withRelease(release.seq(), releaseId);
        }
        store.setReleaseConfirmed(release.seq(), now);
        store.setSetting("platform_desired_manifest", canonical(releaseManifest));
        store.setSetting("platform_desired_release_seq", Long.toString(release.seq()));
        updateRawPrompts(candidate.changes(), prompts);
        projectConnections();
        store.addReleaseEvent(release.seq(), "confirmed", request.actor(),
                SkillPlatformService.safeSession(request.sessionId()), request.reason(),
                Map.of("candidateHash", candidateHash, "baselineHash", active.contentHash(),
                        "afterHash", releaseManifest.contentHash(),
                        "reportSetHash", RuntimeManifest.sha256(canonical(
                                readiness.evidence().stream().map(EvidenceView::reportSeq).sorted().toList())),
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
                    int latest = facade.latestPromptRevision(scope);
                    String value = latest > 0 ? store.promptValue(scope, latest) : null;
                    if (value == null) {
                        var candidate = store.promptCandidate(scope);
                        value = candidate == null ? facade.rawPrompt(scope) : candidate.value();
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
        int active = facade.activePromptRevision(scope);
        String value = active > 0 ? store.promptValue(scope, active) : null;
        return value != null ? value : "";
    }

    boolean bookkeepingReleaseAllowed() {
        var releases = store.releases();
        if (releases.isEmpty()) return true;
        var latest = releases.getFirst();
        long active = facade.activeReleaseSeq();
        if (latest.seq() <= active) return true;
        return "active".equals(latest.status());
    }

    ReleaseView refreshReceipts(long seq) {
        var release = store.release(seq);
        if (release == null) return null;
        if ("active".equals(release.status()) || seq != store.latestReleaseSeq()) return release;
        if (runtime == null) return release;
        var desired = facade.parseManifest(release.manifestJson());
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
            if (!fixedTargets.contains(receipt.instanceId())) {
                anomalies.add("unexpected_instance:" + receipt.instanceId());
            }
        }
        int activeCount = 0;
        boolean allUnverified = true;
        boolean anyMismatch = false;
        var states = new LinkedHashMap<String, Object>();
        for (var target : fixedTargets) {
            var receipt = byId.get(target);
            var existing = release.targets().stream().filter(t -> t.instanceId().equals(target)).findFirst().orElse(null);
            var desiredSeq = existing == null ? seq : existing.desiredSeq();
            var desiredHash = existing == null ? desired.contentHash() : existing.desiredHash();
            var desiredReleaseId = existing == null ? release.releaseId() : existing.desiredReleaseId();
            String state;
            String reason = "";
            String observedHash = "";
            long observedSeq = 0;
            String build = "";
            long lastObserved = clock.getAsLong();
            if (receipt == null) {
                state = "unverified";
                reason = "missing_instance";
            } else {
                observedHash = receipt.contentHash() == null ? "" : receipt.contentHash();
                observedSeq = receipt.releaseSeq();
                build = receipt.buildSha() == null ? "" : receipt.buildSha();
                if (Set.of("unverified", "unreachable").contains(receipt.state())) {
                    state = "unverified";
                    reason = receipt.reason().isBlank() ? "unreachable" : receipt.reason();
                    lastObserved = receipt.releaseSeq() > 0 ? clock.getAsLong() : 0;
                } else if (receipt.releaseSeq() > desiredSeq) {
                    state = "mismatch";
                    reason = "future_release_version";
                    anyMismatch = true;
                } else if (receipt.releaseSeq() < desiredSeq) {
                    state = "pending";
                    reason = "stale_release_seq";
                } else if (!desired.contentHash().equals(observedHash)) {
                    state = "mismatch";
                    reason = "hash_mismatch";
                    anyMismatch = true;
                } else if (!desired.buildSha().equals(build)) {
                    state = "unverified";
                    reason = "build_mismatch";
                } else if (!"active".equals(receipt.state()) && !"observed".equals(receipt.state())) {
                    state = "pending";
                    reason = receipt.reason().isBlank() ? "not_active" : receipt.reason();
                } else {
                    state = "active";
                }
            }
            if ("active".equals(state)) activeCount++;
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
                    if (!id.isBlank()) {
                        store.setSkillStatus(id, switch (change.path("action").asText()) {
                            case "disable" -> "disabled";
                            case "delete" -> "deleted";
                            default -> "active";
                        });
                    }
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
            if (changed) {
                store.addReleaseEvent(seq, "active", "", "", "", Map.of("contentHash", desired.contentHash(),
                        "releaseId", release.releaseId()));
            }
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
    }

    private void applyReleasePrompts(long seq, RuntimeManifest manifest) {
        String metaJson = store.setting("platform_release_meta_" + seq, "");
        String business = facade.promptForManifest(manifest, "business");
        String chat = facade.promptForManifest(manifest, "chat");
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

    void projectConnections() {
        for (var connection : store.connections()) {
            legacy.upsert(new SkillRecord(connection.id(), connection.name(), connection.description(),
                    connection.scope(), connection.mcpUrl(), connection.authHeader(),
                    connection.revoked() ? "" : connection.authValue(), connection.toolsJson(),
                    connection.enabled() && !connection.revoked(), connection.revision(),
                    connection.capabilities()));
        }
    }

    ReleaseView retryRelease(long seq) {
        var release = store.release(seq);
        if (release == null) throw SkillPlatformService.notFound("发布不存在");
        if ("active".equals(release.status())) return release;
        if (store.latestReleaseSeq() != seq) throw SkillPlatformService.conflict("只能重试当前期望发布");
        store.addReleaseEvent(seq, "retry", "", "", "", Map.of("releaseId", release.releaseId()));
        notifier.notifySkillChanged("platform");
        return refreshReceipts(seq);
    }

    ReleaseView recoverRelease(long failedSeq, RecoverRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmed())) {
            throw SkillPlatformService.bad("恢复前需要主动确认原因与前置检查");
        }
        if (request.reason() == null || request.reason().isBlank()) throw SkillPlatformService.bad("恢复必须填写原因");
        var failed = store.release(failedSeq);
        if (failed == null) throw SkillPlatformService.notFound("失败发布不存在");
        if (store.latestReleaseSeq() != failedSeq) throw SkillPlatformService.conflict("只能恢复当前失败发布");
        if ("active".equals(failed.status())) {
            throw SkillPlatformService.conflict("发布已生效，无需失败恢复；请使用正常回滚");
        }
        if (failureInProgressBlocked()) throw SkillPlatformService.conflict("当前发布尚未达到可恢复状态");
        long parentSeq = failed.parentSeq() == null ? facade.activeReleaseSeq() : failed.parentSeq();
        RuntimeManifest predecessor = parentSeq > 0
                ? facade.parseManifest(Objects.requireNonNull(store.release(parentSeq)).manifestJson())
                : facade.manifestForHash(failed.baseHash());
        if (predecessor == null) throw SkillPlatformService.conflict("缺少直接前序清单，需要人工核对");
        if (!predecessor.contentHash().equals(failed.baseHash())) {
            throw SkillPlatformService.conflict("直接前序摘要不匹配，可能已被篡改");
        }
        if (!predecessor.intact()) throw SkillPlatformService.conflict("直接前序清单完整性校验失败");
        var blockers = rollbackCompatibility(predecessor, predecessor);
        if (!blockers.isEmpty()) throw SkillPlatformService.conflict("前序依赖不可用：" + String.join("; ", blockers));
        if (runtime == null) throw SkillPlatformService.conflict("无法核实目标实例");
        var status = runtime.status();
        var expectedTargets = failed.targets().stream().map(TargetView::instanceId).sorted().toList();
        var observedTargets = status.instances().stream().map(RuntimeManifestClient.Receipt::instanceId)
                .sorted().toList();
        if (expectedTargets.isEmpty() || !observedTargets.equals(expectedTargets)
                || new HashSet<>(observedTargets).size() != observedTargets.size()) {
            throw SkillPlatformService.conflict("目标成员已漂移，停止自动恢复");
        }
        for (var receipt : status.instances()) {
            if (Set.of("unverified", "unreachable").contains(receipt.state())) continue;
            boolean isPredecessor = predecessor.contentHash().equals(receipt.contentHash())
                    && receipt.releaseSeq() == parentSeq;
            boolean isFailed = failed.contentHash().equals(receipt.contentHash())
                    && receipt.releaseSeq() == failed.seq();
            if (!isPredecessor && !isFailed) {
                throw SkillPlatformService.conflict("实例 " + receipt.instanceId() + " 处于第三版本，需要人工核对");
            }
        }
        long seq = store.latestReleaseSeq() + 1;
        String releaseId = "recover-" + failedSeq + "-" + predecessor.contentHash().substring(0, 8) + "-" + seq;
        var recoveryManifest = predecessor.withRelease(seq, releaseId);
        var business = facade.promptForManifest(predecessor, "business");
        var chat = facade.promptForManifest(predecessor, "chat");
        String metaJson = store.setting("platform_release_meta_" + parentSeq, "");
        if (!metaJson.isBlank()) {
            try {
                var meta = JSON.readTree(metaJson).path("prompts");
                if (meta.hasNonNull("business")) business = meta.path("business").asText(business);
                if (meta.hasNonNull("chat")) chat = meta.path("chat").asText(chat);
            } catch (IOException ignored) {}
        }
        facade.storeManifestArtifacts(recoveryManifest, business, chat);
        store.setSetting("platform_release_meta_" + seq, canonical(Map.of(
                "prompts", Map.of("business", business, "chat", chat),
                "candidateHash", predecessor.contentHash(), "baselineHash", failed.contentHash(),
                "dependencyHash", "", "recoveryOf", failedSeq, "predecessorSeq", parentSeq)));
        var targets = failed.targets().stream().map(TargetView::instanceId).toList();
        var created = store.createRelease(releaseId, failedSeq, failed.contentHash(), predecessor.contentHash(),
                recoveryManifest.contentHash(), canonical(recoveryManifest), "recovering", parentSeq,
                request.reason(), request.actor() == null ? "" : request.actor(),
                SkillPlatformService.safeSession(request.sessionId()), null, null, targets);
        if (created.seq() != seq) recoveryManifest = recoveryManifest.withRelease(created.seq(), releaseId);
        store.setSetting("platform_desired_manifest", canonical(recoveryManifest));
        store.setSetting("platform_desired_release_seq", Long.toString(created.seq()));
        store.setSetting("platform_business_prompt", business);
        store.setSetting("platform_chat_prompt", chat);
        store.addReleaseEvent(created.seq(), "recovery_requested", request.actor(),
                SkillPlatformService.safeSession(request.sessionId()), request.reason(),
                Map.of("failedReleaseSeq", failedSeq, "predecessorSeq", parentSeq,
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

    CandidateView createRollbackCandidate(long targetSeq) {
        var active = facade.activeManifest();
        if (active == null) throw SkillPlatformService.conflict("缺少当前生效清单");
        if (!bookkeepingReleaseAllowed()) throw SkillPlatformService.conflict("存在未完成或部分生效发布，不能发起普通回滚");
        var latest = store.release(store.latestReleaseSeq());
        if (latest != null && !"active".equals(latest.status())) throw SkillPlatformService.conflict("当前发布未全部生效");
        var target = store.release(targetSeq);
        if (target == null) throw SkillPlatformService.notFound("历史版本不存在");
        var changes = JSON.createObjectNode().put("rollbackTo", targetSeq);
        return createCandidate(new ChangeRequest(facade.activeReleaseSeq(), changes));
    }

    List<ReleaseView> releases() {
        var latestSeq = store.latestReleaseSeq();
        if (latestSeq > 0) {
            var latest = store.release(latestSeq);
            if (latest != null && !"active".equals(latest.status())) facade.refreshReceipts(latestSeq);
        }
        return store.releases();
    }

    ReleaseView release(long seq) {
        var release = store.release(seq);
        if (release == null) throw SkillPlatformService.notFound("发布不存在");
        if (!"active".equals(release.status())) release = facade.refreshReceipts(seq);
        return release;
    }

    PlatformConfig runtimePlatformConfig() {
        var desired = facade.desiredManifest();
        if (desired == null || !facade.migrationAllowed()) return null;
        // The verified migration snapshot precedes release 1. Never signal a legacy fallback.
        boolean initial = desired.releaseSeq() == 0 && facade.activeReleaseSeq() == 0;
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
                accepted, facade.promptForManifest(desired, "business"), facade.promptForManifest(desired, "chat"),
                desired.sources(), desired.chatSources(), desired.skills(), desired.routes(), desired.grants(),
                revoked, toolRevisions, sourceRevisions);
    }
}
