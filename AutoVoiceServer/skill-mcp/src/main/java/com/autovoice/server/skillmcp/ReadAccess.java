package com.autovoice.server.skillmcp;

import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Objects;

/** Each admitted name has exactly one pinned skill, tool, source and schema. */
record ReadAccess(RuntimeManifest.Skill skill, ReadPolicy.Source source, FunctionTool tool) {
    private static final ObjectMapper JSON = new ObjectMapper();
    String key() { return source.id() + "/" + source.tool(); }

    static ReadAccess bind(PlatformConfig p, Map<String, FunctionTool> available, String range, ReadPolicy policy) {
        var skill = p.route(range).orElse(null);
        if (skill == null || !range.equals(skill.range()) || !"llm".equals(skill.scope())
                || !p.routes().contains(new RuntimeManifest.SkillRoute(range, skill.id(), skill.revision()))) return null;
        String name = range.equals("datetime") ? "get_current_datetime" : "maps_weather";
        var refs = skill.bindings().stream().filter(ref -> name.equals(ref.toolName())).toList();
        if (refs.size() != 1) return null;
        var ref = refs.getFirst();
        var definitions = p.sources().stream().filter(s -> "llm".equals(s.scope()) && s.connected())
                .filter(s -> s.tools().stream().anyMatch(t -> name.equals(t.name()))).toList();
        if (definitions.size() != 1 || !definitions.getFirst().id().equals(ref.sourceId())) return null;
        var id = new ReadPolicy.Source(ref.sourceId(), definitions.getFirst().revision(), name, ref.toolRevision());
        var tool = available.get(ref.key());
        if (!policy.approved().contains(id) || tool == null || !tool.executionTraits().readOnly()
                || !schema(tool) || !definitions.getFirst().tools().contains(tool)
                || !Objects.equals(p.toolRevisions().get(ref.key()), id.toolRevision())
                || !Objects.equals(p.sourceRevisions().get(id.id()), id.revision())
                || p.revoked(id.id(), id.revision())) return null;
        var selected = SkillRequestAssembler.selectRead(p, skill, available);
        if (!selected.allowedKeys().contains(ref.key()) || !selected.tools().contains(tool)) return null;
        if (p.grants().stream().filter(g -> g.tools().contains(ref)).count() != 1) return null;
        return new ReadAccess(skill, id, tool);
    }

    private static boolean schema(FunctionTool tool) {
        try {
            var schema = JSON.readTree(tool.parametersJson());
            var properties = schema.path("properties");
            if (!"object".equals(schema.path("type").asText()) || !properties.isObject()) return false;
            if ("maps_weather".equals(tool.name())) return properties.size() == 1
                    && "string".equals(properties.path("city").path("type").asText());
            return properties.size() == 2 && "integer".equals(properties.path("offsetDays").path("type").asText())
                    && "string".equals(properties.path("timezone").path("type").asText());
        } catch (java.io.IOException e) { return false; }
    }

    boolean matches(RegistrySnapshot snapshot, ReadPolicy policy) {
        if (!snapshot.managed()) return false;
        var name = RequestToolProjector.ownerKey("llm", tool.name());
        var session = snapshot.sessions().get(source.id());
        return session != null && session.config().updatedAt() == source.revision()
                && snapshot.toolOwners().get(name) == session && !snapshot.bindings().containsKey(name)
                && !snapshot.driftedTools().contains(key()) && tool.equals(session.tools().get(tool.name()))
                && equals(bind(snapshot.platform(), Map.of(key(), tool), skill.range(), policy));
    }

    static ToolExecutor.ToolFailure denied() {
        return new ToolExecutor.ToolFailure("read not authorized", null, ReadTurn.FailureKind.DENIED);
    }
}
