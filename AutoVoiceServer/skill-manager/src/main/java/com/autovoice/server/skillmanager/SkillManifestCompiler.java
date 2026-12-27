package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.skillmcp.SkillRoutingPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Compiles an explicit candidate diff on top of a consistent baseline into one immutable manifest. */
final class SkillManifestCompiler {
    static final String EVALUATOR_VERSION = "skill-platform-v1/2026-12-17";
    static final String BUSINESS_DEFAULT = DeepSeekLlmProvider.DEFAULT_SYSTEM_PROMPT;
    static final String CHAT_DEFAULT =
            "你是车内陪伴型语音助手，现在处于闲聊模式。自然、简短、有温度地回应；"
            + "不要执行导航或车控，也不要假装已经完成任何现实操作。"
            + "用户表达退出、结束或不想继续聊天时，必须调用 exit_chat；否则绝不调用。";

    private final SkillPlatformStore store;

    SkillManifestCompiler(SkillPlatformStore store) { this.store = store; }

    record Compiled(RuntimeManifest manifest, String businessPrompt, String chatPrompt,
                    JsonNode dependency, String dependencyHash, List<String> blockers,
                    Map<String, SkillRevision> skillRevisions, Map<String, ToolRevision> toolRevisions,
                    Map<String, String> toolRevisionsByKey) {}

    static JsonNode parseChanges(JsonNode node) {
        ObjectNode out = JSON.createObjectNode();
        out.set("skills", node != null && node.path("skills").isArray() ? node.get("skills") : JSON.createArrayNode());
        out.set("prompts", node != null && node.path("prompts").isArray() ? node.get("prompts") : JSON.createArrayNode());
        out.set("connections", node != null && node.path("connections").isArray() ? node.get("connections") : JSON.createArrayNode());
        out.set("tools", node != null && node.path("tools").isArray() ? node.get("tools") : JSON.createArrayNode());
        return out;
    }

    private record SkillChange(String id, int revision, String action) {}
    private record ToolChange(String connectionId, String name) {}

    private static List<SkillChange> skillChanges(JsonNode changes) {
        var list = new ArrayList<SkillChange>();
        for (var item : changes.path("skills")) {
            if (item.isTextual()) {
                list.add(new SkillChange(item.asText(), 0, "update"));
            } else if (item.isObject()) {
                list.add(new SkillChange(item.path("id").asText(""), item.path("revision").asInt(0),
                        item.path("action").asText("update")));
            }
        }
        return list;
    }

    private static List<ToolChange> toolChanges(JsonNode changes) {
        var list = new ArrayList<ToolChange>();
        for (var item : changes.path("tools")) {
            if (item.isTextual()) {
                String value = item.asText();
                int slash = value.indexOf('/');
                if (slash > 0) list.add(new ToolChange(value.substring(0, slash), value.substring(slash + 1)));
            } else if (item.isObject()) {
                list.add(new ToolChange(item.path("connectionId").asText(""), item.path("name").asText("")));
            }
        }
        return list;
    }

    private static List<String> stringChanges(JsonNode array) {
        var list = new ArrayList<String>();
        for (var item : array) {
            if (item.isTextual()) list.add(item.asText());
            else if (item.isObject() && item.hasNonNull("id")) list.add(item.path("id").asText());
        }
        return list;
    }

    Compiled compile(RuntimeManifest base, String baseBusinessRaw, String baseChatRaw, JsonNode rawChanges,
                     long releaseSeq, String releaseId) {
        String build = base == null ? "" : base.buildSha();
        String searchProvider = base == null ? "candidate" : base.searchProvider();
        Map<String, Integer> policy = base == null ? Map.of() : base.policy();
        String model = base == null ? DeepSeekLlmProvider.MODEL : base.model();
        return compile(base, baseBusinessRaw, baseChatRaw, rawChanges, releaseSeq, releaseId,
                build, searchProvider, policy, model);
    }

    Compiled compile(RuntimeManifest base, String baseBusinessRaw, String baseChatRaw, JsonNode rawChanges,
                     long releaseSeq, String releaseId, String buildSha, String searchProvider,
                     Map<String, Integer> policy, String model) {
        return compile(base, baseBusinessRaw, baseChatRaw, rawChanges, releaseSeq, releaseId, buildSha,
                searchProvider, policy, model, base == null ? 0 : base.snapshotVersion());
    }

    Compiled compile(RuntimeManifest base, String baseBusinessRaw, String baseChatRaw, JsonNode rawChanges,
                     long releaseSeq, String releaseId, String buildSha, String searchProvider,
                     Map<String, Integer> policy, String model, long snapshotVersion) {
        JsonNode changes = parseChanges(rawChanges);
        boolean initial = rawChanges != null && rawChanges.path("initial").asBoolean(false);
        var blockers = new ArrayList<String>();
        Map<String, RuntimeManifest.Source> sources = new LinkedHashMap<>();
        Map<String, RuntimeManifest.Source> chatSources = new LinkedHashMap<>();
        Map<String, RuntimeManifest.Skill> skills = new LinkedHashMap<>();
        Map<String, RuntimeManifest.SkillRoute> routes = new LinkedHashMap<>();
        Map<String, RuntimeManifest.SkillGrant> grants = new LinkedHashMap<>();
        Map<String, SkillRevision> skillRevisions = new LinkedHashMap<>();
        Map<String, ToolRevision> toolRevisions = new LinkedHashMap<>();
        Map<String, String> toolRevisionKeys = new LinkedHashMap<>();
        if (base != null) {
            for (var s : base.sources()) sources.put(s.id(), s);
            for (var s : base.chatSources()) chatSources.put(s.id(), s);
            for (var s : base.skills()) skills.put(s.id(), s);
            for (var r : base.routes()) routes.put(r.range(), r);
            for (var g : base.grants()) grants.put(g.skillId(), g);
        }
        String businessRaw = baseBusinessRaw == null ? "" : baseBusinessRaw;
        String chatRaw = baseChatRaw == null ? "" : baseChatRaw;

        var promptRevisions = JSON.createObjectNode();
        // Prompt changes are candidates until confirmed as part of this release.
        for (String scope : stringChanges(changes.path("prompts"))) {
            String value = null;
            if ("business".equals(scope) || "chat".equals(scope)) {
                var candidate = store.promptCandidate(scope);
                if (candidate != null) value = candidate.value();
                var revisions = store.promptRevisions(scope);
                if (!revisions.isEmpty()) {
                    var latest = revisions.getLast();
                    if (value == null) value = String.valueOf(latest.get("value"));
                    if (!value.equals(latest.get("value"))) blockers.add("stale_prompt:" + scope);
                    promptRevisions.put(scope, ((Number) latest.get("revision")).intValue());
                } else blockers.add("missing_prompt_revision:" + scope);
            }
            if (value == null) { blockers.add("missing_prompt:" + scope); continue; }
            if ("business".equals(scope)) businessRaw = value;
            else if ("chat".equals(scope)) chatRaw = value;
            else blockers.add("unknown_prompt_scope:" + scope);
        }
        String businessPrompt = businessRaw.isBlank() ? BUSINESS_DEFAULT : businessRaw;
        String chatPrompt = chatRaw.isBlank() ? CHAT_DEFAULT : chatRaw;

        // Connection and tool changes rebuild only the changed sources from latest discovered revisions.
        Set<String> changedConnections = new LinkedHashSet<>(stringChanges(changes.path("connections")));
        List<ToolChange> toolChanges = toolChanges(changes);
        // Residual platform rows from a previous attempt are not proof of a current catalog.
        Set<ToolChange> verifiedTools = initial ? new HashSet<>(toolChanges) : Set.of();
        for (var tool : toolChanges) changedConnections.add(tool.connectionId());
        if (base == null) {
            for (var connection : store.connections()) changedConnections.add(connection.id());
        }
        for (String connectionId : changedConnections) {
            // Older editors sent all bound sources here, including the code-owned catalog.
            if (DeviceActionCatalog.isVehicleSource(connectionId)) continue;
            var connection = store.connection(connectionId);
            if (connection == null) { blockers.add("missing_connection:" + connectionId); continue; }
            boolean connected = connection.enabled() && !connection.revoked() && !connection.mcpUrl().isBlank();
            var tools = new ArrayList<FunctionTool>();
            for (var tool : store.toolsForConnection(connectionId)) {
                if (!"active".equals(tool.status())) continue;
                if (initial && !verifiedTools.contains(new ToolChange(connectionId, tool.name()))) continue;
                String key = connectionId + "/" + tool.name();
                toolRevisionKeys.put(key, RuntimeManifest.sha256(tool.contentHash()));
                if (connected) {
                    toolRevisions.put(key, tool);
                    tools.add(toFunctionTool(tool));
                }
            }
            tools.sort(Comparator.comparing(FunctionTool::name));
            var source = new RuntimeManifest.Source(connection.id(), connection.revision(), connection.scope(),
                    connection.capabilities(), tools, connected);
            if ("chat".equals(connection.scope())) {
                sources.remove(connectionId);
                chatSources.remove(connectionId);
                if (connected) chatSources.put(connectionId, source);
            } else {
                sources.remove(connectionId);
                chatSources.remove(connectionId);
                if (connected) sources.put(connectionId, source);
            }
        }

        List<SkillChange> skillChanges = skillChanges(changes);
        Set<String> removedSkills = new LinkedHashSet<>();
        for (var change : skillChanges) {
            if ("disable".equals(change.action()) || "delete".equals(change.action())) {
                removedSkills.add(change.id());
                skills.remove(change.id());
                grants.remove(change.id());
                routes.entrySet().removeIf(e -> e.getValue().skillId().equals(change.id()));
            }
        }
        Set<String> changedSkillIds = new LinkedHashSet<>();
        for (var change : skillChanges) {
            if (!Set.of("update", "restore").contains(change.action())) continue;
            if (change.id().isBlank()) { blockers.add("missing_skill_id"); continue; }
            changedSkillIds.add(change.id());
            var revision = change.revision() > 0 ? store.skill(change.id(), change.revision())
                    : store.latestSkill(change.id());
            if (revision == null) { blockers.add("missing_skill:" + change.id()); continue; }
            if (!revision.bindingIssues().isEmpty()) {
                for (var issue : revision.bindingIssues()) blockers.add(issue.kind() + ":" + issue.reference());
                continue;
            }
            compileSkill(revision, sources, chatSources, skills, routes, grants, skillRevisions,
                    toolRevisions, toolRevisionKeys, blockers, !initial);
        }

        // Existing baseline skills must still resolve against candidate sources. A shared tool
        // upgrade or connection change requires every affected skill to be listed in the diff.
        if (base != null) {
            for (var skill : base.skills()) {
                String id = skill.id();
                if (changedSkillIds.contains(id) || removedSkills.contains(id)) continue;
                List<SkillToolRef> refs = skill.bindings().stream()
                        .map(b -> new SkillToolRef(b.sourceId(), b.toolName(), b.toolRevision())).toList();
                bindingsValid(skill.range(), refs, sources, chatSources, toolRevisions,
                        toolRevisionKeys, blockers, "affected_skill_not_in_candidate:" + id);
            }
        }
        boolean needsVehicleSource = skills.values().stream()
                .flatMap(s -> s.bindings().stream())
                .anyMatch(b -> DeviceActionCatalog.isVehicleSource(b.sourceId()));
        if (!needsVehicleSource) {
            sources.remove(DeviceActionCatalog.VEHICLE_SOURCE_ID);
        }

        // Deterministic ordering for identical candidate hashes.
        // Mirror the gateway's built-in capability binding projection so the manifest digest is
        // identical across workspace, isolated evaluation and production instances.
        var navigation = new NavigationCapability(null, NavigationSearchPolicy.DEFAULT);
        var capabilityDescriptors = List.of(navigation.descriptor());
        var sourceFeatures = new LinkedHashMap<String, List<String>>();
        var capabilityBindings = new ArrayList<RuntimeManifest.Binding>();
        for (var source : sources.values().stream().sorted(Comparator.comparing(RuntimeManifest.Source::id)).toList()) {
            var features = new java.util.TreeSet<String>();
            if (navigation.accepts(source.id(), source.scope(), source.declarations())) {
                var tools = new LinkedHashMap<String, FunctionTool>();
                source.tools().forEach(t -> tools.put(t.name(), t));
                var connection = store.connectionRevision(source.id(), Math.toIntExact(source.revision()));
                var bound = navigation.bind(connection == null ? "" : connection.mcpUrl(), tools, (name, args, gate) -> "");
                features.addAll(bound.features());
                var missing = navigation.descriptor().missingTools(source.tools().stream().map(FunctionTool::name).toList());
                boolean ready = bound.tool().isPresent();
                capabilityBindings.add(new RuntimeManifest.Binding(source.id(), source.scope(), navigation.name(),
                        navigation.toolName(), ready ? "active" : "missing_tools", missing,
                        List.copyOf(bound.internalTools())));
            }
            sourceFeatures.put(source.id(), List.copyOf(features));
        }
        var enrichedSources = sources.values().stream().sorted(Comparator.comparing(RuntimeManifest.Source::id))
                .map(s -> new RuntimeManifest.Source(s.id(), s.revision(), s.scope(), s.declarations(), s.tools(),
                        s.connected(), sourceFeatures.getOrDefault(s.id(), List.of()), s.kind()))
                .toList();
        var sortedChat = chatSources.values().stream().sorted(Comparator.comparing(RuntimeManifest.Source::id)).toList();
        var sortedSkills = skills.values().stream().sorted(Comparator.comparing(RuntimeManifest.Skill::id)).toList();
        var sortedRoutes = routes.values().stream().sorted(Comparator.comparing(RuntimeManifest.SkillRoute::range)).toList();
        var sortedGrants = grants.values().stream().sorted(Comparator.comparing(RuntimeManifest.SkillGrant::skillId)).toList();
        var manifest = RuntimeManifest.create("manager", buildSha, snapshotVersion, 0L, "ok",
                businessPrompt, chatPrompt, enrichedSources, sortedChat, sortedSkills, sortedRoutes, sortedGrants,
                capabilityDescriptors, capabilityBindings, searchProvider,
                policy == null ? Map.of() : policy, model, releaseSeq, releaseId);

        ObjectNode dependency = JSON.createObjectNode();
        dependency.put("baseHash", base == null ? "" : base.contentHash());
        dependency.put("candidateHash", manifest.contentHash());
        dependency.put("businessPromptHash", RuntimeManifest.sha256(businessPrompt));
        dependency.put("chatPromptHash", RuntimeManifest.sha256(chatPrompt));
        dependency.put("evaluatorVersion", EVALUATOR_VERSION);
        dependency.put("model", model);
        dependency.put("routingVersion", "router-v1");
        var skillDeps = dependency.putArray("skills");
        for (var skill : sortedSkills) {
            var node = skillDeps.addObject().put("id", skill.id()).put("revision", skill.revision())
                    .put("range", skill.range());
            var revision = skillRevisions.get(skill.id());
            if (revision != null) node.put("contentHash", revision.contentHash());
        }
        var toolDeps = dependency.putObject("tools");
        new TreeMap<>(toolRevisionKeys).forEach(toolDeps::put);
        if (!promptRevisions.isEmpty()) dependency.set("promptRevisions", promptRevisions);
        var fingerprints = new PublishedConnections(ReleaseSnapshots.view(store)).candidateFingerprints(manifest);
        if (!fingerprints.isEmpty()) dependency.set("connectionFingerprints", JSON.valueToTree(fingerprints));
        if (rawChanges != null && rawChanges.has("recoveryBuild")) {
            dependency.put("recoveryBuild", buildSha);
            var parent = store.release(store.latestReleaseSeq());
            if (base != null) {
                dependency.put("recoveryBaseSeq", base.releaseSeq());
                dependency.put("recoveryBaseId", base.releaseId());
            }
            if (parent != null) dependency.set("recoveryTargets", JSON.valueToTree(parent.targets().stream()
                    .map(SkillPlatformModel.TargetView::instanceId).sorted().toList()));
            if (base != null && parent != null && parent.seq() != base.releaseSeq()) {
                dependency.put("recoveryParentSeq", parent.seq());
                dependency.put("recoveryParentId", parent.releaseId());
                dependency.put("recoveryParentHash", parent.contentHash());
            }
            dependency.set("revocations", JSON.valueToTree(new TreeMap<>(store.revocationWatermarks())));
        }
        dependency.set("changes", changes);
        dependency.set("routes", JSON.valueToTree(sortedRoutes));
        dependency.set("prompts", JSON.valueToTree(Map.of("business", businessPrompt, "chat", chatPrompt)));
        String dependencyHash = hash(dependency);

        return new Compiled(manifest, businessPrompt, chatPrompt, dependency, dependencyHash,
                List.copyOf(blockers), Map.copyOf(skillRevisions), Map.copyOf(toolRevisions),
                Map.copyOf(toolRevisionKeys));
    }

    private record SkillToolRef(String sourceId, String toolName, long toolRevision) {}

    private void compileSkill(SkillRevision revision, Map<String, RuntimeManifest.Source> sources,
                              Map<String, RuntimeManifest.Source> chatSources,
                              Map<String, RuntimeManifest.Skill> skills,
                              Map<String, RuntimeManifest.SkillRoute> routes,
                              Map<String, RuntimeManifest.SkillGrant> grants,
                              Map<String, SkillRevision> skillRevisions,
                              Map<String, ToolRevision> toolRevisions,
                              Map<String, String> toolRevisionKeys,
                              List<String> blockers, boolean validateExamples) {
        String range = SkillRouter.normalizeRange(revision.range());
        boolean chat = "chat".equals(range);
        if (range.isEmpty()) {
            blockers.add("unsupported_range:" + revision.id() + ":" + revision.range());
            // Keep the skill for single-skill workspace parsing but never route to it.
            skills.put(revision.id(), new RuntimeManifest.Skill(revision.id(), revision.revision(), revision.range(),
                    revision.name(), revision.instructions(), List.of(), revision.builtin()));
            grants.put(revision.id(), new RuntimeManifest.SkillGrant(revision.id(), revision.range(), List.of()));
            skillRevisions.put(revision.id(), revision);
            return;
        }
        if (revision.builtin()) { blockers.add("builtin_skill_readonly:" + revision.id()); }
        if (revision.name().isBlank() || revision.instructions().isBlank()) {
            blockers.add("incomplete_skill:" + revision.id());
        }
        SkillRouter.RoutingSpec routing = revision.effectiveRouting();
        if (!chat) {
            validateRouting(revision.id(), range, routing, blockers);
        }
        if (validateExamples) {
            if (revision.examples().isEmpty()) blockers.add("missing_examples:" + revision.id());
            else {
                var matchers = new ArrayList<SkillRoutingPolicy.RouteMatcher>();
                if (!chat) matchers.add(new SkillRoutingPolicy.RouteMatcher(range, revision.id(), revision.name(), routing));
                for (var existing : skills.values()) {
                    if (!existing.id().equals(revision.id()) && SkillRouter.isBusinessRange(existing.range())) {
                        matchers.add(new SkillRoutingPolicy.RouteMatcher(existing.range(), existing.id(),
                                existing.name(), existing.effectiveRouting()));
                    }
                }
                boolean positive = false, negative = false;
                for (var example : revision.examples()) {
                    if (example == null || example.input() == null || example.input().isBlank()) continue;
                    var decision = SkillRoutingPolicy.route(example.input(), new SkillRouter.Context("c", "c", "", false,
                            "", false, false, null, null, List.of(range)), matchers);
                    boolean matches = decision.business() && range.equals(decision.range());
                    if (matches) positive = true; else negative = true;
                }
                if (!positive || !negative) blockers.add("missing_positive_or_negative_examples:" + revision.id());
            }
        }
        var scopeSources = chat ? chatSources : sources;
        var validBindings = new ArrayList<RuntimeManifest.SkillTool>();
        Set<String> names = new LinkedHashSet<>();
        for (var binding : revision.bindings()) {
            String key = binding.sourceId() + "/" + binding.toolName();
            if (DeviceActionCatalog.isVehicleSource(binding.sourceId())) {
                if (!DeviceActionCatalog.allowsVehicleBinding(range, binding.toolName(), binding.toolRevision())) {
                    blockers.add("unapproved_tool:" + revision.id() + ":" + key);
                    continue;
                }
                sources.putIfAbsent(DeviceActionCatalog.VEHICLE_SOURCE_ID, DeviceActionCatalog.vehicleSource());
            }
            var tool = resolveTool(binding.sourceId(), binding.toolName(), (int) binding.toolRevision());
            if (tool == null) { blockers.add("dangling_binding:" + revision.id() + ":" + key); continue; }
            var source = scopeSources.get(binding.sourceId());
            if (!isToolPermittedForSkill(source, tool)) {
                blockers.add("unapproved_tool:" + revision.id() + ":" + key); continue;
            }
            if (source == null || !source.connected()) {
                blockers.add("binding_source_unavailable:" + revision.id() + ":" + key); continue;
            }
            var declared = source.tools().stream().filter(t -> t.name().equals(tool.name())).findFirst().orElse(null);
            var expected = toFunctionTool(tool);
            if (declared == null || !Objects.equals(declared.description(), expected.description())
                    || !Objects.equals(declared.parametersJson(), expected.parametersJson())) {
                blockers.add("binding_tool_revision_mismatch:" + revision.id() + ":" + key); continue;
            }
            if (!names.add(binding.toolName())) {
                blockers.add("duplicate_tool_name:" + revision.id() + ":" + binding.toolName()); continue;
            }
            validBindings.add(new RuntimeManifest.SkillTool(binding.sourceId(), binding.toolName(), binding.toolRevision()));
            toolRevisions.put(key, tool);
            toolRevisionKeys.put(key, RuntimeManifest.sha256(tool.contentHash()));
        }
        validBindings.sort(Comparator.comparing(RuntimeManifest.SkillTool::key));
        var skill = new RuntimeManifest.Skill(revision.id(), revision.revision(), range, revision.name(),
                revision.instructions(), validBindings, revision.builtin(), chat ? null : revision.routing());
        skills.put(revision.id(), skill);
        grants.put(revision.id(), new RuntimeManifest.SkillGrant(revision.id(), range, List.copyOf(validBindings)));
        skillRevisions.put(revision.id(), revision);
        var prior = routes.get(range);
        if (prior != null && !prior.skillId().equals(revision.id())) {
            blockers.add("range_occupied:" + range + ":" + prior.skillId());
        } else {
            // Remove an old route if this skill changed range.
            routes.entrySet().removeIf(e -> e.getValue().skillId().equals(revision.id()) && !e.getKey().equals(range));
            routes.put(range, new RuntimeManifest.SkillRoute(range, revision.id(), revision.revision()));
        }
    }

    private boolean bindingsValid(String range, List<SkillToolRef> refs, Map<String, RuntimeManifest.Source> sources,
                                  Map<String, RuntimeManifest.Source> chatSources,
                                  Map<String, ToolRevision> toolRevisions, Map<String, String> toolRevisionKeys,
                                  List<String> blockers, String prefix) {
        String normalized = SkillRouter.normalizeRange(range);
        boolean chat = "chat".equals(normalized);
        if (normalized.isEmpty()) {
            blockers.add(prefix + ":unsupported_range");
            return false;
        }
        boolean ok = true;
        var scopeSources = chat ? chatSources : sources;
        for (var ref : refs) {
            String key = ref.sourceId() + "/" + ref.toolName();
            if (DeviceActionCatalog.isVehicleSource(ref.sourceId())
                    && !DeviceActionCatalog.allowsVehicleBinding(normalized, ref.toolName(), ref.toolRevision())) {
                blockers.add(prefix + ":unapproved_tool:" + key);
                ok = false;
                continue;
            }
            var tool = resolveTool(ref.sourceId(), ref.toolName(), (int) ref.toolRevision());
            var source = scopeSources.get(ref.sourceId());
            if (!isToolPermittedForSkill(source, tool)) {
                blockers.add(prefix + ":tool_revision_changed:" + key); ok = false; continue;
            }
            if (source == null || !source.connected()) {
                blockers.add(prefix + ":source_unavailable:" + key); ok = false; continue;
            }
            var expected = toFunctionTool(tool);
            boolean matches = source.tools().stream().anyMatch(t -> t.name().equals(tool.name())
                    && t.description().equals(expected.description())
                    && t.parametersJson().equals(expected.parametersJson()));
            if (!matches) {
                blockers.add(prefix + ":tool_revision_changed:" + key); ok = false;
            }
        }
        return ok;
    }

    /** Centralized admission seam: read-only MCP tools and code-verified device_action commit tools. */
    static boolean isToolPermittedForSkill(RuntimeManifest.Source source, ToolRevision tool) {
        if (tool == null || !"active".equals(tool.status())) return false;
        String kind = source == null ? "mcp" : source.effectiveKind();
        if ("mcp".equals(kind)) return tool.readOnly();
        if (DeviceActionCatalog.KIND.equals(kind)) return tool.approvedOperation();
        return false;
    }

    private ToolRevision resolveTool(String sourceId, String toolName, int revision) {
        if (DeviceActionCatalog.isVehicleSource(sourceId)) {
            if (revision != DeviceActionCatalog.VEHICLE_REVISION) return null;
            return DeviceActionCatalog.find(sourceId, toolName)
                    .map(SkillManifestCompiler::toDeviceActionToolRevision)
                    .orElse(null);
        }
        return store.tool(sourceId, toolName, revision);
    }

    static ToolRevision toDeviceActionToolRevision(FunctionTool tool) {
        JsonNode schema;
        try { schema = JSON.readTree(tool.parametersJson()); }
        catch (Exception e) { schema = JSON.createObjectNode(); }
        return new ToolRevision(DeviceActionCatalog.VEHICLE_SOURCE_ID, tool.name(), DeviceActionCatalog.VEHICLE_REVISION, tool.description(),
                schema, tool.executionTraits().readOnly(), tool.executionTraits().parallelSafe(),
                tool.executionTraits().cacheSuccess(), tool.executionTraits().approvedOperation(), DeviceActionCatalog.VEHICLE_REVISION, "active");
    }

    private static void validateRouting(String skillId, String range, SkillRouter.RoutingSpec routing,
                                        List<String> blockers) {
        if (!SkillRouter.isBuiltinBusinessRange(range) && routing.keywords().isEmpty()) {
            blockers.add("missing_routing_keywords:" + skillId);
        }
        if (routing.keywords().size() > 40 || routing.excludeKeywords().size() > 40) {
            blockers.add("invalid_routing_spec:" + skillId);
            return;
        }
        for (String kw : routing.keywords()) {
            if (kw.length() < 2 || kw.length() > 32) {
                blockers.add("invalid_routing_spec:" + skillId);
                return;
            }
            if (SkillRoutingPolicy.isHardSystemProtected(kw)) {
                blockers.add("routing_shadowed_by_system:" + skillId + ":" + kw);
            }
        }
        for (String ex : routing.excludeKeywords()) {
            if (ex.length() < 2 || ex.length() > 32) {
                blockers.add("invalid_routing_spec:" + skillId);
                return;
            }
        }
    }

    static FunctionTool toFunctionTool(ToolRevision tool) {
        return new FunctionTool(tool.name(), tool.description(),
                canonical(tool.inputSchema() == null ? JSON.createObjectNode() : tool.inputSchema()),
                new ToolExecutionTraits(tool.readOnly(), tool.parallelSafe(), tool.cacheSuccess(), tool.approvedOperation()));
    }
}
