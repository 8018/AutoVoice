package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import java.util.function.LongSupplier;
import org.springframework.web.server.ResponseStatusException;

/**
 * Evaluation cases/suites management and live LLM/chat prompt+tool assembly previews.
 */
final class SkillPlatformPreviewService {
    private final PlatformManifests manifests;
    private final SkillPlatformStore store;
    private final SkillManifestCompiler compiler;
    private final EvaluationSuiteStore suites;
    private final LongSupplier clock;

    SkillPlatformPreviewService(PlatformManifests manifests, SkillPlatformStore store,
                                SkillManifestCompiler compiler, EvaluationSuiteStore suites, LongSupplier clock) {
        this.manifests = manifests;
        this.store = store;
        this.compiler = compiler;
        this.suites = suites;
        this.clock = clock;
    }

    // ---------- cases / suites ----------

    List<CaseRevision> cases() {
        return List.copyOf(new ArrayList<>(store.latestCases()));
    }

    List<CaseRevision> caseHistory(String caseId) {
        var history = store.caseRevisions(caseId);
        if (history.isEmpty()) throw SkillPlatformRules.notFound("用例不存在");
        return history;
    }

    CaseRevision saveCase(CaseInput input) {
        if (input == null || input.caseId() == null || !input.caseId().matches("[A-Za-z0-9_-]{1,64}")) {
            throw SkillPlatformRules.bad("用例编号无效");
        }
        if (input.body() == null || !input.body().isObject()) throw SkillPlatformRules.bad("用例内容无效");
        var latest = store.latestCases().stream().filter(c -> c.caseId().equals(input.caseId())).findFirst().orElse(null);
        // baseRevision is the latest revision the author edited; new case uses 0.
        if (input.baseRevision() != null) {
            int current = latest == null ? 0 : latest.revision();
            if (input.baseRevision() != current) throw SkillPlatformRules.conflict("用例版本已变化，请重读");
        }
        ObjectNode body = (ObjectNode) input.body().deepCopy();
        body.put("caseId", input.caseId());
        var validated = validateCaseBody(input.caseId(), body);
        store.appendCaseRevision(new CaseRevision(input.caseId(), 0, validated, false, clock.getAsLong()), false);
        return store.latestCases().stream().filter(c -> c.caseId().equals(input.caseId())).findFirst().orElseThrow();
    }

    private JsonNode validateCaseBody(String caseId, JsonNode body) {
        var minimum = EvaluationPlanCompiler.CRITICAL.get(caseId);
        if (minimum != null) {
            if (!minimum.path("input").asText().equals(body.path("input").asText())
                    || !includes(body.path("assertions"), minimum.path("assertions"))) {
                throw SkillPlatformRules.bad("不能弱化最低回归用例断言");
            }
        }
        ObjectNode doc = JSON.createObjectNode();
        var cases = doc.putArray("cases");
        cases.add(body);
        try {
            suites.save(doc);
        } catch (EvaluationSuiteStore.InvalidRow invalid) {
            throw SkillPlatformRules.bad(invalid.getMessage());
        } catch (IOException | SQLException e) {
            throw SkillPlatformRules.bad("用例格式无效");
        }
        return body;
    }

    CaseImportResult importCases(List<CaseInput> inputs) {
        if (inputs == null || inputs.isEmpty()) throw SkillPlatformRules.bad("没有可导入的用例");
        var errors = new ArrayList<Map<String, Object>>();
        var ids = new HashSet<String>();
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            int row = i + 1;
            if (input == null || input.caseId() == null || !input.caseId().matches("[A-Za-z0-9_-]{1,64}")) {
                errors.add(Map.of("row", row, "message", "用例编号无效"));
                continue;
            }
            if (!ids.add(input.caseId())) {
                errors.add(Map.of("row", row, "message", "用例编号重复: " + input.caseId()));
                continue;
            }
            if (input.body() == null || !input.body().isObject()) {
                errors.add(Map.of("row", row, "message", "用例内容无效"));
                continue;
            }
            ObjectNode body = (ObjectNode) input.body().deepCopy();
            body.put("caseId", input.caseId());
            try {
                validateCaseBody(input.caseId(), body);
            } catch (ResponseStatusException invalid) {
                errors.add(Map.of("row", row, "message", Objects.toString(invalid.getReason(), "用例格式无效")));
            }
        }
        if (!errors.isEmpty()) return new CaseImportResult(0, List.of(), List.copyOf(errors));
        var imported = new ArrayList<String>();
        for (var input : inputs) {
            ObjectNode body = (ObjectNode) input.body().deepCopy();
            body.put("caseId", input.caseId());
            store.appendCaseRevision(new CaseRevision(input.caseId(), 0, body, false, clock.getAsLong()), false);
            imported.add(input.caseId());
        }
        return new CaseImportResult(imported.size(), List.copyOf(imported), List.of());
    }

    CaseRevision archiveCase(String caseId, boolean archived) {
        var latest = store.latestCases().stream().filter(c -> c.caseId().equals(caseId)).findFirst().orElse(null);
        if (latest == null) throw SkillPlatformRules.notFound("用例不存在");
        store.setCaseArchived(caseId, archived);
        return store.latestCases().stream().filter(c -> c.caseId().equals(caseId)).findFirst().orElseThrow();
    }

    private static boolean includes(JsonNode actual, JsonNode minimum) {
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
            for (var v : minimum) if (!values.contains(v)) return false;
            return actual.isArray();
        }
        return minimum.equals(actual);
    }

    // ---------- preview (shared compiler with gateway/evaluation) ----------

    SkillManifestCompiler.Compiled compileTrial(SkillRevision skill) {
        var active = manifests.activeManifest();
        if (active == null || skill.builtin() || "chat".equals(skill.range())) {
            throw SkillPlatformRules.conflict("此范围不支持业务技能试跑");
        }
        ObjectNode changes = JSON.createObjectNode();
        changes.putArray("skills").addObject().put("id", skill.id()).put("revision", skill.revision())
                .put("action", "update");
        var sources = changes.putArray("connections");
        skill.bindings().stream().map(ToolBinding::sourceId).distinct()
                .filter(id -> !DeviceActionCatalog.isVehicleSource(id)).forEach(sources::add);
        return compiler.compile(active, manifests.rawPrompt("business"), manifests.rawPrompt("chat"), changes, 0, "preview",
                active.buildSha(), active.searchProvider(), active.policy(), active.model());
    }

    PreviewResult preview(PreviewRequest request) {
        if (request == null || request.input() == null) throw SkillPlatformRules.bad("缺少预览输入");
        RuntimeManifest manifest;
        String business;
        String chat;
        List<String> blockers = List.of();
        if (request.candidateHash() != null && !request.candidateHash().isBlank()) {
            var candidate = store.candidate(request.candidateHash());
            if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
            manifest = candidate.manifest();
            business = manifests.promptForManifest(manifest, "business");
            chat = manifests.promptForManifest(manifest, "chat");
            blockers = candidate.blockers();
        } else if (request.explicitSkillId() != null && !request.explicitSkillId().isBlank()) {
            var active = manifests.activeManifest();
            if (active == null) throw SkillPlatformRules.conflict("缺少生效基线");
            ObjectNode changes = JSON.createObjectNode();
            changes.putArray("skills").addObject().put("id", request.explicitSkillId()).put("action", "update");
            var compiled = compiler.compile(active, manifests.rawPrompt("business"), manifests.rawPrompt("chat"), changes,
                    0, "preview", active.buildSha(), active.searchProvider(), active.policy(), active.model());
            manifest = compiled.manifest();
            business = compiled.businessPrompt();
            chat = compiled.chatPrompt();
            blockers = compiled.blockers();
        } else {
            manifest = manifests.desiredManifest();
            if (manifest == null) throw SkillPlatformRules.conflict("缺少生效清单");
            business = manifests.promptForManifest(manifest, "business");
            chat = manifests.promptForManifest(manifest, "chat");
        }
        var sources = manifest.sources();
        var available = new LinkedHashMap<String, FunctionTool>();
        for (var source : sources) {
            if (!"llm".equals(source.scope()) || !source.connected()) continue;
            for (var tool : source.tools()) available.put(source.id() + "/" + tool.name(), tool);
        }
        SkillRouter.Context routeContext = routeContext(request.context(), request.explicitSkillId());
        var assembled = SkillRequestAssembler.assemble("llm", request.input(), routeContext, business, "",
                "", manifest.skills(), manifest.routes(), manifest.grants(), sources, available);
        List<Map<String, Object>> tools = new ArrayList<>();
        for (var tool : assembled.tools()) {
            var node = new LinkedHashMap<String, Object>();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.put("parametersJson", tool.parametersJson());
            tools.add(node);
        }
        String maskedPrompt = StudioEvidence.mask(assembled.prompt());
        ObjectNode requestBody = JSON.createObjectNode();
        requestBody.put("prompt", assembled.prompt());
        requestBody.set("tools", JSON.valueToTree(assembled.tools().stream().map(t -> Map.of(
                "name", t.name(), "description", t.description(), "parametersJson", t.parametersJson())).toList()));
        String hash = RuntimeManifest.sha256(canonical(requestBody));
        String preview = StudioEvidence.mask(canonical(requestBody));
        return new PreviewResult(assembled.decision().kind().name(), assembled.reason(), assembled.range(),
                assembled.skillId(), assembled.decision().skillId(), maskedPrompt, tools,
                assembled.allowedKeys(), hash, preview, List.copyOf(blockers));
    }

    /** Chat-scope preview shares the same assembler but never mixes business tools/rules. */
    PreviewResult previewChat(PreviewRequest request) {
        if (request == null) throw SkillPlatformRules.bad("缺少聊天预览请求");
        RuntimeManifest manifest;
        String business;
        String chat;
        List<String> blockers = List.of();
        if (request.candidateHash() != null && !request.candidateHash().isBlank()) {
            var candidate = store.candidate(request.candidateHash());
            if (candidate == null) throw SkillPlatformRules.notFound("候选不存在");
            manifest = candidate.manifest();
            business = manifests.promptForManifest(manifest, "business");
            chat = manifests.promptForManifest(manifest, "chat");
            blockers = candidate.blockers();
        } else if (store.promptCandidate("chat") != null) {
            var active = manifests.activeManifest();
            if (active == null) throw SkillPlatformRules.conflict("缺少生效基线");
            ObjectNode changes = JSON.createObjectNode();
            changes.putArray("prompts").add("chat");
            var compiled = compiler.compile(active, manifests.rawPrompt("business"), manifests.rawPrompt("chat"), changes,
                    0, "preview", active.buildSha(), active.searchProvider(), active.policy(), active.model());
            manifest = compiled.manifest();
            business = compiled.businessPrompt();
            chat = compiled.chatPrompt();
            blockers = compiled.blockers();
        } else {
            manifest = manifests.desiredManifest();
            if (manifest == null) throw SkillPlatformRules.conflict("缺少生效清单");
            business = manifests.promptForManifest(manifest, "business");
            chat = manifests.promptForManifest(manifest, "chat");
        }
        var available = new LinkedHashMap<String, FunctionTool>();
        for (var source : manifest.chatSources()) {
            if (!source.connected()) continue;
            for (var tool : source.tools()) available.put(source.id() + "/" + tool.name(), tool);
        }
        var assembled = SkillRequestAssembler.assemble("chat", "", null, business, chat, "",
                manifest.skills(), manifest.routes(), manifest.grants(), manifest.chatSources(), available);
        var tools = new ArrayList<Map<String, Object>>();
        tools.add(Map.of("name", "exit_chat", "description", "仅当用户明确要退出或结束当前闲聊会话时调用",
                "parametersJson", "{\"type\":\"object\",\"properties\":{}}"));
        for (var tool : assembled.tools()) {
            if (tools.stream().anyMatch(t -> tool.name().equals(t.get("name")))) continue;
            var node = new LinkedHashMap<String, Object>();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.put("parametersJson", tool.parametersJson());
            tools.add(node);
        }
        String maskedPrompt = StudioEvidence.mask(assembled.prompt());
        ObjectNode body = JSON.createObjectNode();
        body.put("scope", "chat");
        body.put("prompt", assembled.prompt());
        body.set("tools", JSON.valueToTree(tools));
        String hash = RuntimeManifest.sha256(canonical(body));
        return new PreviewResult("CHAT", "chat_scope", "chat", assembled.skillId(), assembled.skillId(),
                maskedPrompt, tools, assembled.allowedKeys(), hash, StudioEvidence.mask(canonical(body)),
                List.copyOf(blockers));
    }

    private static SkillRouter.Context routeContext(Map<String, Object> attrs, String explicitSkillId) {
        if (attrs == null) attrs = Map.of();
        String conversation = String.valueOf(attrs.getOrDefault("conversationId", "preview"));
        String previousConversation = String.valueOf(attrs.getOrDefault("previousConversationId", conversation));
        String previousRange = String.valueOf(attrs.getOrDefault("previousRange", ""));
        boolean contextValid = Boolean.TRUE.equals(attrs.get("contextValid"));
        String previousInput = String.valueOf(attrs.getOrDefault("previousInput", ""));
        boolean chatEvent = Boolean.TRUE.equals(attrs.get("chatEvent"));
        String explicitRange = attrs.get("explicitRange") == null ? null : String.valueOf(attrs.get("explicitRange"));
        String explicitSkill = explicitSkillId != null ? explicitSkillId
                : attrs.get("explicitSkillId") == null ? null : String.valueOf(attrs.get("explicitSkillId"));
        return new SkillRouter.Context(conversation, previousConversation, previousRange, contextValid,
                previousInput, false, chatEvent, explicitRange, explicitSkill, List.of());
    }
}
