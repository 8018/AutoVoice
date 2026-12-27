package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.SkillPlatformRules.RESERVED_TOOL_NAMES;
import static com.autovoice.server.skillmanager.StudioStore.JSON;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.skillmcp.EndpointCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** External connections, tool revisions and the code-owned vehicle source. */
final class SkillConnections {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private final PlatformManifests manifests;
    private final SkillPlatformStore store;
    private final SkillWebhookNotifier notifier;

    SkillConnections(PlatformManifests manifests, SkillPlatformStore store,
                     SkillWebhookNotifier notifier) {
        this.manifests = manifests;
        this.store = store;
        this.notifier = notifier;
    }

    ConnectionView connectionView(ConnectionRevision connection) {
        var referencedBy = new ArrayList<String>();
        var affected = new ArrayList<String>();
        for (var skill : store.latestSkills()) {
            boolean uses = skill.bindings().stream().anyMatch(b -> b.sourceId().equals(connection.id()));
            if (uses) {
                referencedBy.add(skill.id());
                if (!skill.effectiveRange().equals(connection.scope()) && !"chat".equals(skill.effectiveRange())) {
                    affected.add(skill.id());
                }
            }
        }
        return new ConnectionView(connection.id(), connection.revision(), connection.name(), connection.description(),
                connection.scope(), connection.revoked() ? EndpointCredentials.clean(connection.mcpUrl())
                        : EndpointCredentials.mask(connection.mcpUrl()), connection.authHeader(),
                connection.authValue().isBlank() ? "" : "****", connection.toolsJson(), connection.enabled(),
                connection.capabilities(), connection.revoked(), connection.credentialVersion(),
                List.copyOf(referencedBy), List.copyOf(affected));
    }

    List<ConnectionView> connections() {
        var list = new ArrayList<ConnectionView>();
        for (var c : store.connections()) list.add(connectionView(c));
        list.add(builtinVehicleConnectionView());
        return list;
    }

    private ConnectionView builtinVehicleConnectionView() {
        var refs = store.latestSkills().stream()
                .filter(s -> s.bindings().stream().anyMatch(b -> DeviceActionCatalog.isVehicleSource(b.sourceId())))
                .map(SkillRevision::id).toList();
        return new ConnectionView(DeviceActionCatalog.VEHICLE_SOURCE_ID, DeviceActionCatalog.VEHICLE_REVISION, "内置车控动作",
                "车端终局动作工具（由代码校验参数并下发端侧执行，不经外部 MCP）", "llm",
                "builtin://vehicle", "", "", "[]", true, List.of(), false, "builtin", refs, List.of());
    }

    List<ToolView> toolViews() {
        var latestSkills = store.latestSkills();
        var list = new ArrayList<ToolView>();
        for (var tool : store.latestTools()) {
            var refs = latestSkills.stream().filter(s -> s.bindings().stream()
                    .anyMatch(b -> b.sourceId().equals(tool.connectionId()) && b.toolName().equals(tool.name())))
                    .map(SkillRevision::id).toList();
            list.add(new ToolView(tool.connectionId(), tool.name(), tool.revision(), tool.description(),
                    tool.inputSchema(), tool.readOnly(), tool.parallelSafe(), tool.cacheSuccess(),
                    tool.approvedOperation(), tool.connectionRevision(), tool.status(), tool.contentHash(), refs));
        }
        for (var fn : DeviceActionCatalog.vehicleTools()) {
            var tool = SkillManifestCompiler.toDeviceActionToolRevision(fn);
            var refs = latestSkills.stream().filter(s -> s.bindings().stream()
                    .anyMatch(b -> b.sourceId().equals(tool.connectionId()) && b.toolName().equals(tool.name())))
                    .map(SkillRevision::id).toList();
            list.add(new ToolView(tool.connectionId(), tool.name(), tool.revision(), tool.description(),
                    tool.inputSchema(), tool.readOnly(), tool.parallelSafe(), tool.cacheSuccess(),
                    tool.approvedOperation(), tool.connectionRevision(), tool.status(), tool.contentHash(), refs));
        }
        return List.copyOf(list);
    }

    List<ToolRevision> toolRevisions(String connectionId, String name) {
        if (DeviceActionCatalog.isVehicleSource(connectionId)) {
            return DeviceActionCatalog.find(connectionId, name)
                    .map(fn -> List.of(SkillManifestCompiler.toDeviceActionToolRevision(fn)))
                    .orElse(List.of());
        }
        return store.allToolRevisions(connectionId, name);
    }

    List<Map<String, Object>> connectionImpact(String id) {
        var connection = store.connection(id);
        if (connection == null) throw SkillPlatformRules.notFound("连接不存在");
        var list = new ArrayList<Map<String, Object>>();
        for (var skill : store.latestSkills()) {
            var tools = skill.bindings().stream().filter(b -> b.sourceId().equals(id))
                    .map(ToolBinding::toolName).toList();
            if (!tools.isEmpty()) {
                var impact = new LinkedHashMap<String, Object>();
                impact.put("skillId", skill.id());
                impact.put("range", skill.effectiveRange());
                impact.put("revision", skill.revision());
                impact.put("tools", tools);
                impact.put("active", manifests.activeManifest() != null && manifests.activeManifest().routes().stream()
                        .anyMatch(r -> r.skillId().equals(skill.id())));
                impact.put("action", "先建立候选");
                list.add(impact);
            }
        }
        return list;
    }

    // ---------- skill revisions / lifecycle ----------

    // ---------- connections / tools ----------

    ConnectionView saveConnection(ConnectionInput input) {
        return store.legacy().serializedTransaction(() -> saveDraft(input, false));
    }

    ConnectionView rotateCredential(String id, ConnectionInput input, String actor, String session) {
        if (input == null || !id.equals(input.id()) || input.authValue() == null || input.authValue().isBlank()
                || "****".equals(input.authValue()) || input.authHeader() == null || input.authHeader().isBlank())
            throw SkillPlatformRules.bad("需要明确提供新的凭据引用与认证头");
        return store.legacy().serializedTransaction(() -> {
            var current = store.connection(id);
            if (current == null || !current.revoked()) throw SkillPlatformRules.conflict("仅可替换已撤销凭据");
            var saved = saveDraft(input, true);
            store.addReleaseEvent(null, "credential_rotation_drafted", actor, SkillPlatformRules.safeSession(session),
                    "", Map.of("connectionId", id, "revision", saved.revision()));
            return saved;
        });
    }

    private ConnectionView saveDraft(ConnectionInput input, boolean rotating) {
        if (input == null || input.id() == null || !ID.matcher(input.id()).matches()) {
            throw SkillPlatformRules.bad("连接 ID 无效");
        }
        if (DeviceActionCatalog.isVehicleSource(input.id())) {
            throw SkillPlatformRules.bad("内置车控来源不能配置为外部连接");
        }
        if (!manifests.migrationAllowed()) throw SkillPlatformRules.conflict("迁移存在未解决冲突，已暂停写入与切换");
        var existing = store.connection(input.id());
        int expected = existing == null ? 0 : existing.revision();
        if (input.baseRevision() != null && input.baseRevision() != expected) {
            throw SkillPlatformRules.conflict("连接版本已变化，请重读工作区");
        }
        if (existing != null && input.baseRevision() == null) throw SkillPlatformRules.conflict("缺少基础版本");
        String scope;
        if (input.scope() == null || input.scope().isBlank()) scope = existing == null ? "llm" : existing.scope();
        else if ("llm".equals(input.scope()) || "chat".equals(input.scope())) scope = input.scope();
        else scope = null;
        if (scope == null) throw SkillPlatformRules.bad("不支持的模型域");
        String authValue = input.authValue() == null || input.authValue().isBlank()
                ? (existing == null ? "" : existing.authValue()) : input.authValue();
        String savedUrl = existing == null ? "" : existing.mcpUrl();
        String url = ConnectionSecrets.restore(input.mcpUrl(), rotating ? EndpointCredentials.clean(savedUrl) : savedUrl);
        String header = input.authHeader() == null ? (existing == null ? "" : existing.authHeader()) : input.authHeader();
        if (existing != null) ConnectionSecrets.requireExplicitChange(url, header, authValue, savedUrl,
                existing.authHeader(), existing.authValue());
        ConnectionSecrets.requireCleanAddress(url);
        ConnectionSecrets.validate(url, header, authValue);
        if (ConnectionSecrets.previouslyRevoked(store, input.id(), url, authValue))
            throw SkillPlatformRules.conflict("不能重用已撤销的凭据");
        String toolsJson = input.toolsJson() == null ? (existing == null ? "[]" : existing.toolsJson()) : input.toolsJson();
        try {
            var parsed = JSON.readTree(toolsJson);
            if (!parsed.isArray()) throw SkillPlatformRules.bad("工具清单格式无效");
        } catch (IOException e) {
            throw SkillPlatformRules.bad("工具清单格式无效");
        }
        var body = new ConnectionRevision(input.id(), expected + 1,
                input.name() == null ? (existing == null ? "" : existing.name()) : input.name(),
                input.description() == null ? (existing == null ? "" : existing.description()) : input.description(),
                scope,
                url, header,
                authValue, toolsJson,
                input.enabled() == null ? (existing == null || existing.enabled()) : input.enabled(),
                input.capabilities() == null ? (existing == null ? null : existing.capabilities()) : input.capabilities(),
                false, "");
        if (existing != null && existing.revoked() && !rotating) throw SkillPlatformRules.conflict("已撤销凭据的连接不能通过编辑恢复");
        store.appendConnectionRevision(body);
        return connectionView(store.connection(input.id()));
    }

    ImportResult importTools(String connectionId, List<ToolInfo> discovered) {
        var connection = store.connection(connectionId);
        if (connection == null) throw SkillPlatformRules.notFound("连接不存在");
        if (discovered == null || discovered.isEmpty()) throw SkillPlatformRules.bad("未发现可用工具");
        Map<String, JsonNode> selection = new HashMap<>();
        try {
            var arr = JSON.readTree(connection.toolsJson());
            if (arr.isArray()) {
                for (var item : arr) {
                    if (item.path("name").isTextual()) selection.put(item.path("name").asText(), item);
                }
            }
        } catch (IOException ignored) {}
        boolean explicit = !selection.isEmpty();
        var resultTools = new ArrayList<Map<String, Object>>();
        int added = 0;
        var affected = new LinkedHashSet<String>();
        for (var info : discovered) {
            if (info == null || info.name() == null || info.name().isBlank()) continue;
            if (RESERVED_TOOL_NAMES.contains(info.name())) {
                throw SkillPlatformRules.bad("工具名与保留工具冲突 " + info.name());
            }
            var selected = selection.get(info.name());
            if (explicit && (selected == null || !selected.path("enabled").asBoolean(false))) continue;
            boolean readOnly = selected != null && selected.path("readOnly").asBoolean(false);
            boolean parallelSafe = selected != null && selected.path("parallelSafe").asBoolean(false);
            boolean cacheSuccess = selected != null && selected.path("cacheSuccess").asBoolean(false);
            boolean approved = selected != null && selected.path("approvedOperation").asBoolean(false);
            JsonNode schema = JSON.valueToTree(info.inputSchema() == null ? Map.of("type", "object") : info.inputSchema());
            var before = store.toolsForConnection(connectionId).stream()
                    .filter(t -> t.name().equals(info.name())).findFirst().orElse(null);
            var saved = store.appendToolRevision(connectionId, info.name(), info.description(),
                    schema, readOnly, parallelSafe, cacheSuccess, approved, connection.revision(), "active");
            boolean isNew = before == null || before.revision() != saved.revision();
            if (isNew) added++;
            for (var skill : store.latestSkills()) {
                if (skill.bindings().stream().anyMatch(b -> b.sourceId().equals(connectionId)
                        && b.toolName().equals(info.name()) && (before == null || b.toolRevision() != saved.revision()))) {
                    affected.add(skill.id());
                }
            }
            var node = new LinkedHashMap<String, Object>();
            node.put("name", saved.name());
            node.put("revision", saved.revision());
            node.put("description", saved.description());
            node.put("readOnly", saved.readOnly());
            node.put("affected", isNew);
            resultTools.add(node);
        }
        return new ImportResult(connectionId, connection.revision(), resultTools.size(), added,
                resultTools, List.copyOf(affected),
                added == 0 ? "工具无变化" : "已生成新的工具修订；请在候选中核对受影响技能");
    }

    ConnectionView revokeCredential(String connectionId, String actor, String sessionId) {
        var result = store.legacy().serializedTransaction(() -> {
            var c = store.connection(connectionId);
            if (c == null) throw SkillPlatformRules.notFound("连接不存在");
            if (!c.revoked()) {
                int revision = store.appendConnectionRevision(new ConnectionRevision(c.id(), c.revision() + 1,
                        c.name(), c.description(), c.scope(), EndpointCredentials.clean(c.mcpUrl()), c.authHeader(), "", c.toolsJson(),
                        c.enabled(), c.capabilities(), true, ""));
                store.addReleaseEvent(null, "credential_revoked", actor, SkillPlatformRules.safeSession(sessionId), "",
                        Map.of("connectionId", c.id(), "credentialVersion", c.credentialVersion(), "through", revision));
            }
            store.legacy().disableCredential(connectionId);
            return connectionView(store.connection(connectionId));
        });
        notifier.notifySkillChanged("platform");
        return result;
    }
}
