package com.autovoice.server.skillmanager;
import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;
import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.function.LongSupplier;

/** Compiles immutable candidates, including compatibility with historical releases. */
final class SkillCandidates {
    private final PlatformManifests manifests;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final SkillPlatformEvaluation evaluation;
    private final LongSupplier clock;

    SkillCandidates(PlatformManifests manifests, SkillPlatformStore store, SkillManifestCompiler compiler,
                    SkillPlatformEvaluation evaluation, LongSupplier clock) {
        this.manifests = manifests;
        this.store = store;
        this.compiler = compiler;
        this.evaluation = evaluation;
        this.clock = clock;
    }

    // ---------- candidates ----------

    CandidateView createCandidate(ChangeRequest request) {
        if (!manifests.migrationAllowed()) throw SkillPlatformRules.conflict("迁移存在未解决冲突，已暂停切换");
        var active = manifests.activeManifest();
        if (active == null) throw SkillPlatformRules.conflict("缺少当前生效清单");
        long baseSeq = manifests.activeReleaseSeq();
        if (request == null || request.changes() == null || !request.changes().isObject()) {
            throw SkillPlatformRules.bad("缺少候选变更");
        }
        if (request.baseReleaseSeq() != null && request.baseReleaseSeq() != baseSeq) {
            throw SkillPlatformRules.conflict("基线已变化，请基于最新生效版本重新建立候选");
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
            if (target == null) throw SkillPlatformRules.bad("回滚目标不存在");
            var targetManifest = manifests.parseManifest(target.manifestJson());
            if (targetManifest == null) throw SkillPlatformRules.conflict("回滚目标清单不可用");
            blockers = rollbackCompatibility(targetManifest, active);
            String rawB = manifests.rawPrompt("business");
            String rawC = manifests.rawPrompt("chat");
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
            String rawB = manifests.rawPrompt("business");
            String rawC = manifests.rawPrompt("chat");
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
        manifests.storeManifestArtifacts(candidateManifest, businessPrompt, chatPrompt);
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

    List<String> rollbackCompatibility(RuntimeManifest target, RuntimeManifest current) {
        var blockers = new ArrayList<String>();
        if (current != null && !Objects.equals(target.buildSha(), current.buildSha())) {
            blockers.add("build_incompatible");
        }
        var sources = new ArrayList<RuntimeManifest.Source>();
        sources.addAll(target.sources());
        sources.addAll(target.chatSources());
        var revoked = store.revocationWatermarks();
        for (var source : sources) {
            if (DeviceActionCatalog.isVehicleSource(source.id()) || DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                if (!DeviceActionCatalog.vehicleSource().equals(source) || target.chatSources().contains(source))
                    blockers.add("rollback_dependency_unavailable:" + source.id());
                continue;
            }
            var connection = store.connectionRevision(source.id(), Math.toIntExact(source.revision()));
            if (source.revision() <= revoked.getOrDefault(source.id(), -1L)
                    || connection == null || connection.revoked() || connection.mcpUrl().isBlank()
                    || !connection.enabled()) {
                blockers.add("rollback_dependency_unavailable:" + source.id());
            }
        }
        for (var skill : target.skills()) {
            for (var binding : skill.bindings()) {
                if (DeviceActionCatalog.isVehicleSource(binding.sourceId())) {
                    if (!target.sources().contains(DeviceActionCatalog.vehicleSource())
                            || !DeviceActionCatalog.allowsVehicleBinding(skill.range(), binding.toolName(), binding.toolRevision()))
                        blockers.add("rollback_tool_revision_unavailable:" + skill.id() + ":" + binding.key());
                    continue;
                }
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
        if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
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
}
