package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolFailure;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;

/**
 * 启用的 skill 内存快照：启动异步首拉 + 定时兜底轮询 + webhook 触发重拉。
 * 平台不可达 → 保留上次成功快照；单 skill MCP 连接失败 → 跳过该 skill。
 * 模型请求通过 requestTools 固定提示词、工具和执行路由；独立调用持有短租约。
 */
public final class McpSkillRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(McpSkillRegistry.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SELECTOR_RESULT_LIMIT = 8;

    private final SkillPlatformClient client;
    private final RequestToolProjector projector;
    private final SystemPromptStore promptStore;
    private final ChatSystemPromptStore chatPromptStore;
    private final SkillPlatformSyncLoop syncLoop;
    private final McpSessionPool pool;
    private final List<ToolCapability> capabilities;
    private final Object publication = new Object();
    private boolean closed;

    private volatile RegistrySnapshot snapshot = RegistrySnapshot.empty();
    private List<InstalledSource> installed = List.of();
    private String lastRefreshStatus = "starting";
    /** Credential ids emergency-revoked by the platform; checked even by in-flight leases. */
    private final CredentialRevocations revocations;
    private final SkillPlatformSyncLoop revocationLoop;
    private final List<DenialEvent> denials = new CopyOnWriteArrayList<>();

    /** No endpoint, authentication, transport or mutable sessions leave the registry. */
    record InstalledSource(String id, long revision, String scope, List<String> declarations,
                                  List<FunctionTool> tools, boolean connected, String kind) {}
    public record RuntimeState(long version, long createdAtMs, String status, String systemPrompt,
                               List<RuntimeManifest.Source> sources, List<RuntimeManifest.Source> chatSources,
                               List<FunctionTool.CapabilityDescriptor> capabilities,
                               List<RuntimeManifest.Binding> bindings, PlatformConfig platform) {
        public RuntimeState {
            sources = List.copyOf(sources);
            chatSources = List.copyOf(chatSources);
            capabilities = List.copyOf(capabilities);
            bindings = List.copyOf(bindings);
        }
    }
    /** Sanitized refusal record; never contains arguments, endpoints or credentials. */
    public record DenialEvent(long atMs, String kind, String name, String reason, String range, String skillId) {}

    public RuntimeState runtimeState() {
        RegistrySnapshot current;
        List<InstalledSource> sources;
        String status;
        synchronized (publication) {
            current = snapshot;
            sources = installed;
            status = lastRefreshStatus;
            if ("ok".equals(status) && current.sessions().values().stream()
                    .anyMatch(session -> revocations.expired(session.config()))) status = "unverified";
            if ("ok".equals(status) && current.sessions().values().stream()
                    .anyMatch(session -> revocations.blocks(session.config()))) status = "revoked";
        }
        // Never call extension code while holding the publication monitor.
        var bound = new LinkedHashMap<String, ToolCapability.Binding>();
        for (var capability : capabilities) {
            var binding = current.bindings().get(RequestToolProjector.ownerKey("llm", capability.toolName()));
            if (binding != null) bound.put(capability.name(), binding);
        }
        return RuntimeReceipt.describe(current.version(), current.createdAtMs(), status,
                current.systemPrompt(), sources, capabilities, bound, current.platform());
    }

    private static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue",
            "exit_chat", SelectorToolInjector.GET, SelectorToolInjector.EXECUTE);

    public RegistrySnapshot currentSnapshot() { return snapshot; }

    public PlatformConfig platformConfig() { return snapshot.platform(); }

    public List<DenialEvent> denialEvents() { return List.copyOf(denials); }

    public void clearDenialEvents() { denials.clear(); }

    /** Explicit emergency revocation is effective immediately for in-flight leases too. */
    public void revokeCredential(String connectionId) {
        revocations.revoke(connectionId);
    }

    public Set<String> revokedConnections() {
        var current = snapshot;
        var denied = new LinkedHashSet<>(revocations.ids());
        current.sessions().forEach((id, session) -> {
            if (!revocations.blocks(session.config())) denied.remove(id);
        });
        return Set.copyOf(denied);
    }

    public McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                            SystemPromptStore promptStore, long pollMs, long connectTimeoutMs,
                            BiFunction<SkillConfig, Long, McpToolSession> sessionFactory) {
        this(client, injector, promptStore, new ChatSystemPromptStore(), pollMs, connectTimeoutMs,
                sessionFactory);
    }

    public McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                            SystemPromptStore promptStore, ChatSystemPromptStore chatPromptStore,
                            long pollMs, long connectTimeoutMs,
                            BiFunction<SkillConfig, Long, McpToolSession> sessionFactory) {
        this(client, injector, promptStore, chatPromptStore, pollMs, connectTimeoutMs, sessionFactory, List.of());
    }

    public McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                            SystemPromptStore promptStore, ChatSystemPromptStore chatPromptStore,
                            long pollMs, long connectTimeoutMs,
                            BiFunction<SkillConfig, Long, McpToolSession> sessionFactory,
                            List<ToolCapability> capabilities) {
        this(client, injector, promptStore, chatPromptStore, pollMs, connectTimeoutMs, sessionFactory, capabilities, (stage, text) -> {});
    }

    private final ContentSafetyPolicy safety;
    public McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                            SystemPromptStore promptStore, ChatSystemPromptStore chatPromptStore,
                            long pollMs, long connectTimeoutMs,
                            BiFunction<SkillConfig, Long, McpToolSession> sessionFactory,
                            List<ToolCapability> capabilities, ContentSafetyPolicy safety) {
        this.safety = Objects.requireNonNull(safety);
        this.client = client;
        this.revocations = new CredentialRevocations(client.isEnabled() ? client.checkpoint() : null, System::nanoTime);
        this.revocationLoop = new SkillPlatformSyncLoop(15_000, this::refreshRevocations);
        this.projector = new RequestToolProjector(injector, this::currentSnapshot, this::acquirePublication,
                this::dispatch, this::readAuthorized);
        this.promptStore = promptStore;
        this.chatPromptStore = chatPromptStore;
        this.syncLoop = new SkillPlatformSyncLoop(pollMs, this::refresh);
        this.pool = new McpSessionPool(sessionFactory, connectTimeoutMs);
        this.capabilities = List.copyOf(capabilities);
        snapshot = new RegistrySnapshot(0, Map.of(), Map.of(), Map.of(), promptStore.get(), chatPromptStore.get(), 0);
    }

    /** 启动：异步首拉一次 + 按 pollMs 定时轮询（daemon 线程，不阻塞启动）。 */
    public void start() {
        syncLoop.start();
        if (client.isEnabled()) revocationLoop.startDelayed();
    }

    /** webhook 通知后立即异步重拉。 */
    public void refreshAsync() {
        syncLoop.request();
    }

    /** 同步重拉（start 的调度与测试都走它）。 */
    public synchronized void refresh() {
        try {
            if (!closed) refreshInternal();
        } catch (RuntimeException e) {
            // 顶层守卫：任何未预期异常都不能穿透到 scheduleWithFixedDelay（ScheduledExecutor
            // 会静默取消后续轮询）；保留旧快照继续服务
            LOG.warn("skill registry refresh failed, keep {} sessions", snapshot.sessions().size(), e);
            synchronized (publication) { lastRefreshStatus = "rejected"; }
        }
    }

    public Map<String, Long> acknowledgedRevocations() { return revocations.acknowledged(); }

    private void refreshRevocations() {
        if (!client.isEnabled()) return;
        long requestedAt = System.nanoTime();
        try {
            revocations.confirm(client.fetchRevocations(), requestedAt);
        } catch (IOException | RuntimeException failure) {
            LOG.warn("credential revocations unavailable, retaining previous fences", failure);
        }
    }

    private void refreshInternal() {
        refreshRevocations();
        PlatformConfig nextPlatform;
        try {
            var fetched = client.fetchPlatformConfig();
            nextPlatform = fetched == null ? PlatformConfig.disabled() : fetched;
        } catch (RuntimeException invalid) {
            LOG.warn("platform config rejected, keep previous snapshot", invalid);
            synchronized (publication) { lastRefreshStatus = "rejected"; }
            return;
        }
        RegistrySnapshot previous = snapshot;
        // A trusted manager may be multiple releases ahead. A missing parent prevents
        // installing its catalogue, but cannot prolong an explicitly revoked lease.
        if (nextPlatform.managed()) {
            PlatformManifestValidator.validateReleaseIdentity(nextPlatform);
            revocations.observe(nextPlatform);
        }
        PlatformManifestValidator.validateReleaseTransition(previous.platform(), nextPlatform);
        List<SkillConfig> configs;
        try {
            configs = client.fetchEnabled();
        } catch (IOException e) {
            LOG.warn("skill platform pull failed, keep {} sessions", snapshot.sessions().size(), e);
            synchronized (publication) { lastRefreshStatus = "unreachable"; }
            return; // 平台不可达：保留旧快照
        }
        PlatformManifestValidator.validateConnections(nextPlatform, configs, client.isEnabled(), revocations);
        Map<String, McpToolSession> next = new LinkedHashMap<>();
        Map<String, McpToolSession> nextOwners = new LinkedHashMap<>();
        Map<String, ToolCapability.Binding> bindings = new LinkedHashMap<>();
        Map<String, String> bindingSources = new LinkedHashMap<>();
        String prompt;
        String chatPrompt;
        try {
            for (SkillConfig cfg : configs) {
                if (!cfg.enabled()) continue;
                if (DeviceActionCatalog.isVehicleSource(cfg.id()))
                    throw new IllegalArgumentException("reserved device source " + cfg.id());
                revocations.check(cfg);
                var session = pool.connect(cfg, next);
                if (session != null) {
                    if (nextPlatform.managed() && !cfg.equals(session.config()))
                        throw new IllegalArgumentException("unexpected session configuration");
                    session.guard(revocations);
                }
                var tools = session == null ? Map.<String,FunctionTool>of() : session.tools();
                var scope = cfg.normalizedScope();
                for (String name : tools.keySet()) {
                    if (RESERVED_TOOL_NAMES.contains(name) || capabilities.stream().anyMatch(p -> p.toolName().equals(name)))
                        throw new IllegalArgumentException("reserved tool " + name);
                    if (nextOwners.putIfAbsent(RequestToolProjector.ownerKey(scope, name), session) != null)
                        throw new IllegalArgumentException("duplicate " + scope + " tool " + name);
                }
            }
            // Check name conflicts before hiding any source tools.
            for (SkillConfig cfg : configs) {
                if (!cfg.enabled()) continue;
                String scope = cfg.normalizedScope();
                var session = next.get(cfg.id());
                var tools = session == null ? Map.<String,FunctionTool>of() : Map.copyOf(session.tools());
                for (var provider : capabilities) {
                    if (!provider.accepts(cfg.id(), scope, cfg.capabilities())) continue;
                    var bound = provider.bind(cfg.mcpUrl(), tools, (name, args, gate) -> {
                        if (!tools.containsKey(name)) throw new McpToolException("undeclared source tool " + name);
                        return session.callTool(name, args, gate);
                    });
                    String key = RequestToolProjector.ownerKey(scope, provider.toolName());
                    if (RESERVED_TOOL_NAMES.contains(provider.toolName()) || bindings.putIfAbsent(key, bound) != null
                            || bound.tool().filter(tool -> !tool.name().equals(provider.toolName())).isPresent())
                        throw new IllegalArgumentException("invalid capability binding " + provider.name());
                    bindingSources.put(key, cfg.id());
                    for (String hidden : bound.internalTools()) nextOwners.remove(RequestToolProjector.ownerKey(scope, hidden), session);
                }
            }
            Set<String> drifted = new LinkedHashSet<>();
            PlatformManifestValidator.validatePlatformConfig(nextPlatform, next, drifted);
            if (nextPlatform.managed()) {
                prompt = nextPlatform.businessPrompt();
                chatPrompt = nextPlatform.chatPrompt();
            } else {
                prompt = client.fetchSystemPrompt();
                chatPrompt = client.fetchChatSystemPrompt();
            }
            var candidate = new RegistrySnapshot(previous.version() + 1, next, nextOwners, bindings,
                    prompt != null ? prompt : previous.systemPrompt(),
                    chatPrompt != null ? chatPrompt : previous.chatSystemPrompt(), System.currentTimeMillis(),
                    nextPlatform, drifted, bindingSources);
            var declaredSources = new LinkedHashMap<String, RuntimeManifest.Source>();
            for (var declared : nextPlatform.sources()) {
                declaredSources.put(declared.id(), declared);
            }
            for (var declared : nextPlatform.chatSources()) declaredSources.put(declared.id(), declared);
            List<InstalledSource> projectionList = new ArrayList<>();
            for (var c : configs) {
                if (!c.enabled() || (!nextPlatform.managed() && !"llm".equals(c.normalizedScope()))) continue;
                var session = next.get(c.id());
                if (nextPlatform.managed()) {
                    var declared = declaredSources.get(c.id());
                    if (declared == null || !declared.connected() || DeviceActionCatalog.KIND.equals(declared.effectiveKind())) continue;
                    var verifiedTools = declared.tools().stream().filter(t -> {
                        String key = declared.id() + "/" + t.name();
                        if (drifted.contains(key) || session == null) return false;
                        var discovered = session.tools().get(t.name());
                        return t.equals(discovered);
                    }).map(t -> session.tools().get(t.name())).toList();
                    var actual = session.config();
                    projectionList.add(new InstalledSource(actual.id(), actual.updatedAt(), actual.scope(),
                            actual.capabilities(), verifiedTools, verifiedTools.size() == declared.tools().size(), declared.kind()));
                } else {
                    projectionList.add(new InstalledSource(c.id(), c.updatedAt(), c.normalizedScope(), c.capabilities(),
                            session == null ? List.of() : List.copyOf(session.tools().values()), session != null, null));
                }
            }
            if (nextPlatform.managed()) {
                for (var declared : declaredSources.values()) {
                    if (!DeviceActionCatalog.KIND.equals(declared.effectiveKind()) || !declared.connected()) continue;
                    var verifiedTools = declared.tools().stream()
                            .filter(t -> !drifted.contains(declared.id() + "/" + t.name())
                                    && DeviceActionCatalog.matches(declared.id(), t))
                            .toList();
                    projectionList.add(new InstalledSource(declared.id(), declared.revision(), declared.scope(),
                            declared.declarations(), verifiedTools, !verifiedTools.isEmpty(), declared.kind()));
                }
            }
            var projection = List.copyOf(projectionList);
            revocations.installed(nextPlatform);
            synchronized (publication) {
                snapshot = candidate;
                installed = projection;
                lastRefreshStatus = prompt == null || projection.stream().anyMatch(s -> !s.connected())
                        || !drifted.isEmpty() ? "degraded" : nextPlatform.hasRevokedSources() ? "revoked" : "ok";
            }
        } catch (RuntimeException failure) {
            pool.discard(previous, next);
            throw failure;
        }
        pool.retire(previous, next);
        // prompt store 只在确有新值时写入:拉取失败(null)保留旧值(既有语义)
        if (prompt != null && !prompt.equals(previous.systemPrompt())) {
            promptStore.set(prompt);
            LOG.info("system prompt updated ({} chars)", prompt.length());
        }
        if (chatPrompt != null && !chatPrompt.equals(previous.chatSystemPrompt())) {
            chatPromptStore.set(chatPrompt);
            LOG.info("chat system prompt updated ({} chars)", chatPrompt.length());
        }
        LOG.info("skill registry refreshed: v{} {} sessions ({} tools)",
                snapshot.version(), next.size(), snapshot.toolCount());
    }

    public RegistrySnapshot.Lease lease() {
        synchronized (publication) { return snapshot.acquire(); }
    }

    public List<FunctionTool> enabledToolSpecs() { return projector.specs(snapshot, "llm", null); }
    public List<FunctionTool> enabledChatToolSpecs() { return projector.specs(snapshot, "chat", null); }

    private RequestToolProjector.Publication acquirePublication() {
        synchronized (publication) {
            return new RequestToolProjector.Publication(snapshot, snapshot.acquire());
        }
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt) {
        return projector.requestTools(scope, builtins, defaultPrompt);
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt,
                                     String explicitSkill) {
        return projector.requestTools(scope, builtins, defaultPrompt, explicitSkill);
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt,
                                     String explicitSkill, ReadPolicy policy) {
        return projector.requestTools(scope, builtins, defaultPrompt, explicitSkill, policy);
    }

    private boolean readAuthorized(RegistrySnapshot pinned, ReadAccess access, ReadPolicy policy) {
        var live = snapshot;
        var session = pinned.sessions().get(access.source().id());
        if (session == null || revocations.blocks(session.config()) || !access.matches(live, policy)) return false;
        var actual = live.sessions().get(access.source().id());
        return actual != null && session.config().equals(actual.config());
    }

    public String callTool(String name, String args) { return callTool("llm", name, args); }

    public String callToolWithTrace(String name, String args, ToolCallTrace trace) {
        return invoke("llm", name, args, trace);
    }

    public String callTool(String scope, String name, String args) {
        return invoke(scope, name, args, ToolCallTrace.NONE);
    }

    private String invoke(String scope, String name, String args, ToolCallTrace trace) {
        RegistrySnapshot current;
        RegistrySnapshot.Lease lease;
        synchronized (publication) {
            current = snapshot;
            lease = current.acquire();
        }
        try (lease) { return dispatch(current, scope, name, args, trace, null, null, null, null); }
    }

    private String dispatch(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                            ToolCapability.Invocation invocation) {
        return dispatch(current, scope, name, args, trace, invocation, null, null, null);
    }

    private String dispatch(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                            ToolCapability.Invocation invocation, Set<String> allowed, String range, String skillId) {
        if ("chat".equals(scope)) return execute(current, scope, name, args, trace, invocation, allowed, range, skillId);
        safety.check("mcp-name", name);
        safety.check("mcp-arguments", args);
        String value = execute(current, scope, name, args, trace, invocation, allowed, range, skillId);
        safety.check("mcp-result", value);
        return value;
    }

    private void deny(String kind, String name, String reason, String range, String skillId) {
        denials.add(new DenialEvent(System.currentTimeMillis(), kind, name, reason,
                range == null ? "" : range, skillId == null ? "" : skillId));
    }

    private String execute(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                           ToolCapability.Invocation invocation, Set<String> allowed, String range, String skillId) {
        if (SelectorToolInjector.GET.equals(name)) {
            if (allowed != null && allowed.isEmpty()) {
                deny(scope, name, "unauthorized_tool", range, skillId);
                throw new McpToolException("no authorized tool: " + name);
            }
            return searchTools(current, scope, args, allowed);
        }
        boolean selected = SelectorToolInjector.EXECUTE.equals(name);
        String requestedSkillId = null;
        if (selected) {
            try {
                JsonNode request = JSON.readTree(args);
                if (request.has("skillId")) requestedSkillId = request.path("skillId").asText();
                var allowedFields = new LinkedHashSet<String>();
                request.fieldNames().forEachRemaining(allowedFields::add);
                if (allowedFields.size() != 2 || !allowedFields.contains("name") || !allowedFields.contains("arguments")
                        || !request.path("arguments").isObject()) throw new IllegalArgumentException();
                name = request.path("name").asText("");
                if (name.isBlank()) throw new IllegalArgumentException();
                args = request.path("arguments").toString();
            } catch (Exception e) {
                deny(scope, "mcp_tools_execute", "invalid_selector_arguments", range, skillId);
                throw new McpToolException("invalid mcp_tools_execute arguments", e);
            }
        }
        try {
            JsonNode parsedArgs = JSON.readTree(args);
            if (parsedArgs != null && parsedArgs.isObject() && parsedArgs.has("skillId")) {
                deny(scope, name, "externally_supplied_skill_id", range, skillId);
                throw new McpToolException("external skill id is not accepted");
            }
        } catch (IOException ignored) {
            // Argument shape is validated by target tool; non-object JSON is rejected below.
        }
        var key = RequestToolProjector.ownerKey(scope, name);
        var bound = current.bindings().get(key);
        var owner = current.toolOwners().get(key);
        String ownerSource = bound != null ? current.bindingSource(key)
                : owner == null ? null : sourceIdOf(current, owner);
        if (bound == null && owner == null && allowed != null) {
            // Managed business skills may explicitly grant read-only MCP tools hidden from
            // unscoped/system paths by a capability facade.
            for (String grantKey : allowed) {
                int slash = grantKey.indexOf('/');
                if (slash <= 0 || !name.equals(grantKey.substring(slash + 1))) continue;
                String candidateSource = grantKey.substring(0, slash);
                var session = current.sessions().get(candidateSource);
                if (session != null && scope.equals(session.scope()) && session.tools().containsKey(name)) {
                    owner = session;
                    ownerSource = candidateSource;
                    break;
                }
            }
        }
        if (allowed != null) {
            if (requestedSkillId != null && !requestedSkillId.equals(skillId)) {
                deny(scope, name, "foreign_skill_id", range, skillId);
                throw new McpToolException("foreign skill id rejected");
            }
            if (ownerSource == null || !allowed.contains(ownerSource + "/" + name)) {
                deny(scope, name, "unauthorized_tool", range, skillId);
                throw new McpToolException("tool not authorized for this request: " + name);
            }
        }
        FunctionTool tool = bound != null ? bound.tool().orElse(null) : owner == null ? null : owner.tools().get(name);
        if (tool == null) {
            if (allowed != null) deny(scope, name, "no_owner", range, skillId);
            throw new McpToolException("no " + scope + " skill owns tool: " + name);
        }
        var origin = ownerSource == null ? null : current.sessions().get(ownerSource);
        if (origin != null && revocations.blocks(origin.config())) {
            deny(scope, name, "credential_revoked", range, skillId);
            throw new McpToolException("credential revoked for source " + ownerSource);
        }
        if (ownerSource != null && current.driftedTools().contains(ownerSource + "/" + name)) {
            deny(scope, name, "schema_drift", range, skillId);
            throw new McpToolException("schema drift for tool " + name);
        }
        if (selected && !tool.executionTraits().readOnly())
            throw new McpToolException("selected tool is not approved read-only: " + name);
        try {
            trace.stages().start();
            if (origin != null) revocations.check(origin.config());
            if (bound == null) return owner.callTool(name, args, trace.stages());
            return invocation == null ? bound.execute(args, trace)
                    : invocation.execute(bound, current.version(), args, trace);
        } catch (McpToolException error) {
            throw error;
        } catch (ToolFailure error) {
            throw new McpToolException(error.getMessage(), error,
                    com.autovoice.server.agentloop.ReadTurn.FailureKind.valueOf(error.kind()));
        }
    }

    private static String sourceIdOf(RegistrySnapshot current, McpToolSession owner) {
        for (var entry : current.sessions().entrySet()) {
            if (entry.getValue() == owner) return entry.getKey();
        }
        return null;
    }

    private String searchTools(RegistrySnapshot current, String scope, String argumentsJson, Set<String> allowed) {
        return McpToolSearchSupport.searchTools(JSON, RequestToolProjector.rawToolSpecs(current, scope, allowed), argumentsJson);
    }

    public long lastRefreshMs() {
        return snapshot.createdAtMs();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        syncLoop.close();
        revocationLoop.close();
        RegistrySnapshot previous = snapshot;
        synchronized (publication) {
            snapshot = RegistrySnapshot.empty();
            installed = List.of();
            lastRefreshStatus = "closed";
        }
        pool.retire(previous, Map.of());
    }
}
