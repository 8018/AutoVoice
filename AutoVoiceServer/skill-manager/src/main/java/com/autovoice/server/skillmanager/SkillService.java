package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/** skill 业务：CRUD、启停、脱敏（管理端掩码 / 网关拉取明文）、变更后 webhook 通知。 */
public final class SkillService {

    static final String MASKED = "****";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SqliteSkillStore store;
    private final SkillWebhookNotifier notifier;
    private final LongSupplier clock;
    private final RuntimeManifestClient runtime;

    public SkillService(SqliteSkillStore store, SkillWebhookNotifier notifier, LongSupplier clock,
                        RuntimeManifestClient runtime) {
        this.store = store;
        this.notifier = notifier;
        this.clock = clock;
        this.runtime = runtime;
    }

    public List<SkillResponse> list(boolean gatewayView) {
        return list(gatewayView, false);
    }

    List<SkillResponse> list(boolean gatewayView, boolean allowLegacyBootstrap) {
        if (gatewayView) return store.transaction(() -> {
            var raw = store.getSetting("platform_desired_manifest").filter(s -> !s.isBlank())
                    .or(() -> store.getSetting("platform_active_manifest"));
            if (raw.isEmpty()) return store.findAll(true).stream().map(row -> toResponse(row, true)).toList();
            try {
                var manifest = SkillPlatformModel.JSON.readValue(raw.get(),
                        com.autovoice.server.contracts.skill.RuntimeManifest.class);
                // Legacy admin installations may still bootstrap an empty catalog. These unversioned
                // rows are never eligible for installation by a managed gateway.
                if (allowLegacyBootstrap && manifest.releaseSeq() == 0 && manifest.sources().isEmpty()
                        && manifest.chatSources().isEmpty())
                    return store.findAll(true).stream().map(row -> toResponse(row, true)).toList();
                return new PublishedConnections(new SkillPlatformStore(store)).enabled(manifest);
            } catch (java.io.IOException failure) {
                throw SkillPlatformRules.conflict("发布清单不可用");
            }
        });
        List<SkillResponse> out = new ArrayList<>();
        for (SkillRecord r : store.findAll(false)) {
            out.add(toResponse(r, false));
        }
        return out;
    }

    public SkillResponse get(String id, boolean gatewayView) {
        SkillRecord r = store.findById(id);
        return r == null ? null : toResponse(r, gatewayView);
    }

    public boolean exists(String id) {
        return store.findById(id) != null;
    }

    public synchronized SkillResponse create(SkillRequest req) {
        if (exists(req.id())) throw new ResponseStatusException(HttpStatus.CONFLICT, "连接 ID 已存在");
        SkillRecord r = new SkillRecord(req.id(), str(req.name()), str(req.description()), scope(req.scope()),
                str(req.mcpUrl()), str(req.authHeader()), str(req.authValue()),
                req.toolsJson() == null ? "[]" : req.toolsJson(),
                req.enabled() != null && req.enabled(), clock.getAsLong(), req.capabilities());
        return save(null, r);
    }

    public synchronized SkillResponse update(String id, SkillRequest req) {
        SkillRecord old = store.findById(id);
        if (old == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "连接不存在");
        String targetScope = req.scope() == null || req.scope().isBlank()
                ? old.scope() : scope(req.scope());
        SkillRecord r = new SkillRecord(id, Objects.requireNonNullElse(req.name(), old.name()),
                Objects.requireNonNullElse(req.description(), old.description()), targetScope,
                Objects.requireNonNullElse(req.mcpUrl(), old.mcpUrl()),
                Objects.requireNonNullElse(req.authHeader(), old.authHeader()),
                // 留空（null/空串）= 保留旧值
                (req.authValue() == null || req.authValue().isBlank())
                        ? old.authValue() : req.authValue(),
                Objects.requireNonNullElse(req.toolsJson(), old.toolsJson()),
                req.enabled() != null ? req.enabled() : old.enabled(),
                clock.getAsLong(), req.capabilities() == null ? old.capabilities() : req.capabilities());
        return save(old, r);
    }

    public synchronized void delete(String id) {
        store.delete(id);
        notifier.notifySkillChanged(id);
    }

    public synchronized SkillResponse setEnabled(String id, boolean enabled) {
        SkillRecord old = store.findById(id);
        if (old == null) {
            // controller 已守卫 exists()，此为防御：NotFound 语义，避免静默 NPE
            throw new IllegalStateException("skill not found: " + id);
        }
        SkillRecord r = new SkillRecord(id, old.name(), old.description(), old.scope(), old.mcpUrl(),
                old.authHeader(), old.authValue(), old.toolsJson(), enabled, clock.getAsLong(), old.capabilities());
        return save(old, r);
    }

    private SkillResponse save(SkillRecord old, SkillRecord r) {
        validate(old, r);
        store.upsert(r);
        notifier.notifySkillChanged(r.id());
        return toResponse(r, false);
    }

    private static boolean sameSource(SkillRecord old, SkillRecord next) {
        return old != null && old.scope().equals(next.scope()) && old.mcpUrl().equals(next.mcpUrl())
                && old.authHeader().equals(next.authHeader()) && old.authValue().equals(next.authValue());
    }

    private void validate(SkillRecord old, SkillRecord next) {
        var declared = next.capabilities();
        boolean explicit = declared != null && !declared.isEmpty();
        boolean changed = old == null ? explicit : !Objects.equals(old.capabilities(), declared);
        // A rename, description edit or deactivation must preserve even a retired capability.
        if (!changed && sameSource(old, next) && old.toolsJson().equals(next.toolsJson())
                && (!next.enabled() || old.enabled())) return;

        RuntimeManifest manifest;
        try {
            manifest = runtime.installation();
        } catch (ResponseStatusException unavailable) {
            if (changed || explicit || (old != null && declared == null && !old.scope().equals(next.scope())))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "网关能力目录未核实，无法更改能力绑定");
            return; // Ordinary tools and existing implicit defaults remain editable offline.
        }
        var catalog = manifest.capabilities();
        if (changed && old != null && old.capabilities() != null) {
            for (var previous : old.capabilities()) {
                if (catalog.stream().noneMatch(c -> c.name().equals(previous)))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "能力已从目录移除，请保留原声明 " + previous);
            }
        }
        if (explicit) {
            if (declared.size() != 1)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每个连接只能声明一个能力");
            String name = declared.getFirst();
            var descriptor = catalog.stream().filter(c -> c.name().equals(name)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知能力 " + name));
            if (!descriptor.scope().equals(next.scope()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 不支持模型域 " + next.scope());
        }
        var bindings = catalog.stream().filter(c -> c.accepts(next.id(), next.scope(), declared)).toList();
        Set<String> tools = selectedTools(next, old, manifest);
        for (var descriptor : catalog) {
            if (tools.contains(descriptor.toolName()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "上游工具与能力重名 " + descriptor.toolName());
        }
        if (explicit) {
            if (tools.isEmpty() && emptySelection(next.toolsJson()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "尚未核实此连接的工具，请先发现工具");
            for (var binding : bindings) {
                var missing = binding.missingTools(tools);
                if (!missing.isEmpty())
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, binding.displayName()
                            + " 缺少工具 " + missingDescription(binding, missing));
            }
        }
        if (!next.enabled()) return;
        for (var other : store.findAll(true)) {
            if (next.id().equals(other.id()) || !next.scope().equals(other.scope())) continue;
            for (var binding : bindings) {
                if (binding.accepts(other.id(), other.scope(), other.capabilities()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            binding.displayName() + " 已绑定到 " + other.id());
            }
            var otherTools = selectedTools(other, other, manifest);
            for (var tool : tools) {
                if (otherTools.contains(tool))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "工具 " + tool + " 与连接 " + other.id() + " 重名");
            }
        }
    }

    private static String missingDescription(CapabilityDescriptor descriptor, List<String> missing) {
        var parts = new ArrayList<String>();
        descriptor.requiredAll().stream().filter(missing::contains).forEach(parts::add);
        if (descriptor.requiredAny().stream().anyMatch(missing::contains))
            parts.add("至少一项 " + String.join(" 或 ", descriptor.requiredAny()));
        return String.join("、", parts);
    }

    private static boolean emptySelection(String json) {
        return json.isBlank() || json.matches("\\s*\\[\\s*]\\s*");
    }

    private static Set<String> selectedTools(SkillRecord source, SkillRecord saved, RuntimeManifest manifest) {
        var names = new LinkedHashSet<String>();
        if (emptySelection(source.toolsJson())) {
            // Empty means all gateway-discovered tools. Never borrow discovery from an old endpoint
            // or a revision that used an explicit subset.
            if (sameSource(saved, source) && emptySelection(saved.toolsJson())) {
                manifest.sources().stream().filter(s -> s.connected() && s.id().equals(source.id())
                        && s.scope().equals(source.scope()) && s.revision() == saved.updatedAt())
                        .flatMap(s -> s.tools().stream()).forEach(tool -> names.add(tool.name()));
            }
            return names;
        }
        try {
            var array = JSON.readTree(source.toolsJson());
            if (!array.isArray()) throw new IOException();
            for (var item : array) {
                String name = item.path("name").asText("");
                if (name.isBlank()) throw new IOException();
                if (item.path("enabled").asBoolean(false)) names.add(name);
                else names.remove(name);
            }
        } catch (IOException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工具清单格式无效 " + source.id());
        }
        return names;
    }

    /** 脱敏：网关视图（service token 拉取）返回明文；管理端视图非空即 "****"。 */
    public SkillResponse toResponse(SkillRecord r, boolean gatewayView) {
        String authValue = gatewayView ? r.authValue()
                : (r.authValue() == null || r.authValue().isBlank() ? "" : MASKED);
        return new SkillResponse(r.id(), r.name(), r.description(), r.scope(), r.mcpUrl(),
                r.authHeader(), authValue, r.toolsJson(), r.enabled(), r.updatedAt(), r.capabilities());
    }

    private static String scope(String value) {
        return "chat".equals(value) ? "chat" : "llm";
    }

    private static String str(String value) {
        return value == null ? "" : value;
    }
}
