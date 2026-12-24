package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.contracts.DeviceActionCatalog;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.RequestMemory;
import com.autovoice.server.contracts.RuntimeManifest;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SkillRouter;
import com.autovoice.server.contracts.ToolCapability;
import com.autovoice.server.contracts.ToolProvider;
import com.autovoice.server.contracts.ToolExecutor;
import com.autovoice.server.contracts.ToolFailure;
import com.autovoice.server.contracts.ToolCallTrace;
import com.autovoice.server.contracts.TurnContext;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    private final ToolInjector injector;
    private final SystemPromptStore promptStore;
    private final ChatSystemPromptStore chatPromptStore;
    private final long pollMs;
    private final long connectTimeoutMs;
    private final BiFunction<SkillConfig, Long, McpToolSession> sessionFactory;
    private final List<ToolCapability> capabilities;
    private final Object publication = new Object();
    private boolean closed;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "skill-registry");
        t.setDaemon(true);
        return t;
    });

    private volatile RegistrySnapshot snapshot = RegistrySnapshot.empty();
    private List<InstalledSource> installed = List.of();
    private String lastRefreshStatus = "starting";
    /** Credential ids emergency-revoked by the platform; checked even by in-flight leases. */
    private final Set<String> revokedConnections = ConcurrentHashMap.newKeySet();
    private final List<DenialEvent> denials = new CopyOnWriteArrayList<>();

    /** No endpoint, authentication, transport or mutable sessions leave the registry. */
    public record InstalledSource(String id, long revision, String scope, List<String> declarations,
                                  List<FunctionTool> tools, boolean connected) {}
    public record RuntimeState(long version, long createdAtMs, String status, String systemPrompt,
                               List<InstalledSource> sources, List<ToolCapability> capabilities,
                               Map<String,ToolCapability.Binding> bound) {}
    /** Sanitized refusal record; never contains arguments, endpoints or credentials. */
    public record DenialEvent(long atMs, String kind, String name, String reason, String range, String skillId) {}

    public RuntimeState runtimeState() {
        synchronized (publication) {
            var bound = new LinkedHashMap<String,ToolCapability.Binding>();
            for (var capability : capabilities) {
                var binding = snapshot.bindings().get(ownerKey("llm",capability.toolName()));
                if (binding != null) bound.put(capability.name(),binding);
            }
            return new RuntimeState(snapshot.version(),snapshot.createdAtMs(),lastRefreshStatus,
                    snapshot.systemPrompt(),installed,capabilities,Map.copyOf(bound));
        }
    }
    private static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue",
            "exit_chat", SelectorToolInjector.GET, SelectorToolInjector.EXECUTE);

    public RegistrySnapshot currentSnapshot() { return snapshot; }

    public PlatformConfig platformConfig() { return snapshot.platform(); }

    public List<DenialEvent> denialEvents() { return List.copyOf(denials); }

    public void clearDenialEvents() { denials.clear(); }

    /** Explicit emergency revocation is effective immediately for in-flight leases too. */
    public void revokeCredential(String connectionId) {
        if (connectionId != null && !connectionId.isBlank()) revokedConnections.add(connectionId);
    }

    public Set<String> revokedConnections() { return Set.copyOf(revokedConnections); }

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
        this.injector = injector;
        this.promptStore = promptStore;
        this.chatPromptStore = chatPromptStore;
        this.pollMs = pollMs < 1 ? 600_000 : pollMs;
        this.connectTimeoutMs = connectTimeoutMs < 1 ? 5_000 : connectTimeoutMs;
        this.sessionFactory = sessionFactory;
        this.capabilities = List.copyOf(capabilities);
        snapshot = new RegistrySnapshot(0, Map.of(), Map.of(), Map.of(), promptStore.get(), chatPromptStore.get(), 0);
    }

    /** 启动：异步首拉一次 + 按 pollMs 定时轮询（daemon 线程，不阻塞启动）。 */
    public void start() {
        scheduler.execute(this::refresh);
        scheduler.scheduleWithFixedDelay(this::refresh, pollMs, pollMs, TimeUnit.MILLISECONDS);
    }

    /** webhook 通知后立即异步重拉。 */
    public void refreshAsync() {
        scheduler.execute(this::refresh);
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

    private void refreshInternal() {
        List<SkillConfig> configs;
        try {
            configs = client.fetchEnabled();
        } catch (IOException e) {
            LOG.warn("skill platform pull failed, keep {} sessions", snapshot.sessions().size(), e);
            synchronized (publication) { lastRefreshStatus = "unreachable"; }
            return; // 平台不可达：保留旧快照
        }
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
        validateReleaseTransition(previous.platform(), nextPlatform);

        Map<String, McpToolSession> next = new LinkedHashMap<>();
        Map<String, McpToolSession> nextOwners = new LinkedHashMap<>();
        Map<String, ToolCapability.Binding> bindings = new LinkedHashMap<>();
        Map<String, String> bindingSources = new LinkedHashMap<>();
        String prompt;
        String chatPrompt;
        try {
            for (SkillConfig cfg : configs) {
                if (!cfg.enabled()) continue;
                if (next.containsKey(cfg.id())) throw new IllegalArgumentException("duplicate source " + cfg.id());
                McpToolSession session = null;
                try {
                    session = sessionFactory.apply(cfg, connectTimeoutMs);
                    next.put(cfg.id(), session);
                } catch (RuntimeException e) {
                    LOG.warn("skill {} mcp connect failed, skip", cfg.id(), e);
                }
                var tools = session == null ? Map.<String,FunctionTool>of() : session.tools();
                var scope = cfg.normalizedScope();
                for (String name : tools.keySet()) {
                    if (RESERVED_TOOL_NAMES.contains(name) || capabilities.stream().anyMatch(p -> p.toolName().equals(name)))
                        throw new IllegalArgumentException("reserved tool " + name);
                    if (nextOwners.putIfAbsent(ownerKey(scope, name), session) != null)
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
                    String key = ownerKey(scope, provider.toolName());
                    if (RESERVED_TOOL_NAMES.contains(provider.toolName()) || bindings.putIfAbsent(key, bound) != null
                            || bound.tool().filter(tool -> !tool.name().equals(provider.toolName())).isPresent())
                        throw new IllegalArgumentException("invalid capability binding " + provider.name());
                    bindingSources.put(key, cfg.id());
                    for (String hidden : bound.internalTools()) nextOwners.remove(ownerKey(scope, hidden), session);
                }
            }
            Set<String> drifted = new LinkedHashSet<>();
            validatePlatformConfig(nextPlatform, next, drifted);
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
            var declaredLlm = new LinkedHashMap<String, RuntimeManifest.Source>();
            for (var declared : nextPlatform.sources()) {
                if ("llm".equals(declared.scope())) declaredLlm.put(declared.id(), declared);
            }
            List<InstalledSource> projectionList = new ArrayList<>();
            for (var c : configs) {
                if (!c.enabled() || !"llm".equals(c.normalizedScope())) continue;
                var session = next.get(c.id());
                if (nextPlatform.managed()) {
                    var declared = declaredLlm.get(c.id());
                    if (declared == null || !declared.connected()) continue;
                    var verifiedTools = declared.tools().stream().filter(t -> {
                        String key = declared.id() + "/" + t.name();
                        if (drifted.contains(key) || session == null) return false;
                        var discovered = session.tools().get(t.name());
                        return discovered != null && Objects.equals(discovered.description(), t.description())
                                && Objects.equals(discovered.parametersJson(), t.parametersJson());
                    }).toList();
                    projectionList.add(new InstalledSource(declared.id(), declared.revision(), declared.scope(),
                            declared.declarations(), verifiedTools, session != null && !verifiedTools.isEmpty()
                            || session != null && declared.tools().isEmpty()));
                } else {
                    projectionList.add(new InstalledSource(c.id(), c.updatedAt(), c.normalizedScope(), c.capabilities(),
                            session == null ? List.of() : List.copyOf(session.tools().values()), session != null));
                }
            }
            if (nextPlatform.managed()) {
                for (var declared : declaredLlm.values()) {
                    if (!DeviceActionCatalog.KIND.equals(declared.effectiveKind()) || !declared.connected()) continue;
                    var verifiedTools = declared.tools().stream()
                            .filter(t -> !drifted.contains(declared.id() + "/" + t.name())
                                    && DeviceActionCatalog.matches(declared.id(), t))
                            .toList();
                    projectionList.add(new InstalledSource(declared.id(), declared.revision(), declared.scope(),
                            declared.declarations(), verifiedTools, !verifiedTools.isEmpty()));
                }
            }
            var projection = List.copyOf(projectionList);
            synchronized (publication) {
                snapshot = candidate;
                installed = projection;
                revokedConnections.clear();
                revokedConnections.addAll(nextPlatform.revokedConnections());
                lastRefreshStatus = prompt == null || projection.stream().anyMatch(s -> !s.connected())
                        || !drifted.isEmpty() ? "degraded" : "ok";
            }
        } catch (RuntimeException failure) {
            next.values().stream().filter(session -> !previous.sessions().containsValue(session)).forEach(McpToolSession::close);
            throw failure;
        }
        retire(previous, next);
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

    private static void validateReleaseTransition(PlatformConfig previous, PlatformConfig next) {
        if (previous.managed() && !next.managed())
            throw new IllegalArgumentException("managed release unavailable; keeping previous snapshot");
        if (!next.managed() || !previous.managed()) return;
        if (next.releaseSeq() < previous.releaseSeq())
            throw new IllegalArgumentException("stale release sequence " + next.releaseSeq());
        if (next.releaseSeq() == previous.releaseSeq() && !next.contentHash().equals(previous.contentHash())
                && !previous.sameInitialProjection(next))
            throw new IllegalArgumentException("conflicting content for release sequence " + next.releaseSeq());
        if (next.releaseSeq() > previous.releaseSeq() && !next.acceptedFromHashes().isEmpty()
                && !next.acceptedFromHashes().contains(previous.contentHash()))
            throw new IllegalArgumentException("release precondition mismatch");
    }

    private static void validatePlatformConfig(PlatformConfig platform, Map<String, McpToolSession> sessions,
                                               Set<String> drifted) {
        if (!platform.managed()) return;
        Map<String, RuntimeManifest.Skill> skills = new LinkedHashMap<>();
        for (var skill : platform.skills()) {
            if (!SkillRouter.isSupportedRange(skill.range()))
                throw new IllegalArgumentException("unsupported skill range " + skill.range());
            if (skills.put(skill.id(), skill) != null)
                throw new IllegalArgumentException("duplicate skill " + skill.id());
            Set<String> names = new LinkedHashSet<>();
            for (var binding : skill.bindings()) {
                if (!names.add(binding.toolName()))
                    throw new IllegalArgumentException("duplicate skill tool " + binding.toolName());
            }
        }
        Set<String> ranges = new LinkedHashSet<>();
        for (var route : platform.routes()) {
            if (!SkillRouter.isSupportedRange(route.range()))
                throw new IllegalArgumentException("unsupported route range " + route.range());
            if (!ranges.add(route.range()))
                throw new IllegalArgumentException("duplicate route range " + route.range());
            var skill = skills.get(route.skillId());
            if (skill == null || skill.revision() != route.skillRevision() || !skill.range().equals(route.range()))
                throw new IllegalArgumentException("route does not match skill revision " + route.range());
        }
        Map<String, RuntimeManifest.Source> declared = new LinkedHashMap<>();
        for (var group : List.of(platform.sources(), platform.chatSources())) {
            for (var source : group) {
                String key = source.scope() + "\u0000" + source.id();
                if (declared.put(key, source) != null)
                    throw new IllegalArgumentException("duplicate declared source " + source.id());
                Long expectedRevision = platform.sourceRevisions().get(source.id());
                if (expectedRevision != null && expectedRevision != source.revision())
                    throw new IllegalArgumentException("source revision mismatch " + source.id());
                if (!source.connected()) continue;
                if (DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                    for (var declaredTool : source.tools()) {
                        if (!DeviceActionCatalog.matches(source.id(), declaredTool)) {
                            drifted.add(source.id() + "/" + declaredTool.name());
                        }
                    }
                    continue;
                }
                var session = sessions.get(source.id());
                if (session == null)
                    throw new IllegalArgumentException("declared source unavailable: " + source.id());
                for (var declaredTool : source.tools()) {
                    String toolKey = source.id() + "/" + declaredTool.name();
                    Long expectedToolRevision = platform.toolRevisions().get(toolKey);
                    var ref = source.tools().stream().filter(t -> t.name().equals(declaredTool.name())).findFirst();
                    if (ref.isEmpty()) continue;
                    // Catalog drift: verified tools must keep exact description and schema.
                    var discovered = session.tools().get(declaredTool.name());
                    if (discovered != null && (!Objects.equals(discovered.description(), declaredTool.description())
                            || !Objects.equals(discovered.parametersJson(), declaredTool.parametersJson()))) {
                        drifted.add(toolKey);
                    }
                }
            }
        }
        Map<String, RuntimeManifest.SkillGrant> grants = new LinkedHashMap<>();
        for (var grant : platform.grants()) {
            if (grants.put(grant.skillId(), grant) != null)
                throw new IllegalArgumentException("duplicate grant " + grant.skillId());
        }
        for (var skill : platform.skills()) {
            var grant = grants.get(skill.id());
            List<RuntimeManifest.SkillTool> allowed = grant == null ? List.of() : grant.tools();
            if (grant == null && !skill.bindings().isEmpty())
                throw new IllegalArgumentException("missing grant " + skill.id());
            if (grant != null && !grant.range().equals(skill.range()))
                throw new IllegalArgumentException("grant range mismatch " + skill.id());
            if (!allowed.isEmpty() && !skill.bindings().containsAll(allowed))
                throw new IllegalArgumentException("grant exceeds skill binding " + skill.id());
            for (var ref : allowed) {
                if (!skill.bindings().contains(ref))
                    throw new IllegalArgumentException("unbound grant tool " + ref.key());
                String declaredKey = skill.scope() + "\u0000" + ref.sourceId();
                var source = declared.get(declaredKey);
                if (source == null || !source.connected())
                    throw new IllegalArgumentException("unverified source " + ref.sourceId());
                var declaredTool = source.tools().stream().filter(t -> t.name().equals(ref.toolName())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("undeclared tool " + ref.key()));
                Long expectedRevision = platform.toolRevisions().get(ref.key());
                if (expectedRevision != null && expectedRevision != ref.toolRevision())
                    throw new IllegalArgumentException("tool revision mismatch " + ref.key());
                Long sourceRevision = platform.sourceRevisions().get(ref.sourceId());
                if (sourceRevision != null && sourceRevision != source.revision())
                    throw new IllegalArgumentException("source revision mismatch " + ref.sourceId());
                if (DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                    if (!DeviceActionCatalog.matches(ref.sourceId(), declaredTool)) {
                        drifted.add(ref.key());
                    }
                    continue;
                }
                var session = sessions.get(ref.sourceId());
                if (session == null)
                    throw new IllegalArgumentException("granted source unavailable: " + ref.sourceId());
                var discovered = session.tools().get(ref.toolName());
                if (discovered == null || !Objects.equals(discovered.description(), declaredTool.description())
                        || !Objects.equals(discovered.parametersJson(), declaredTool.parametersJson()))
                    drifted.add(ref.key());
            }
        }
    }

    private static void retire(RegistrySnapshot previous, Map<String,McpToolSession> next) {
        var retiring = previous.sessions().values().stream().filter(s -> !next.containsValue(s)).toList();
        if (!previous.isIdle()) LOG.info("deferring retirement of {} sessions for v{}", retiring.size(), previous.version());
        previous.retire(() -> retiring.forEach(McpToolSession::close));
    }

    public RegistrySnapshot.Lease lease() {
        synchronized (publication) { return snapshot.acquire(); }
    }

    public List<FunctionTool> enabledToolSpecs() { return specs(snapshot, "llm", null); }
    public List<FunctionTool> enabledChatToolSpecs() { return specs(snapshot, "chat", null); }

    private List<FunctionTool> specs(RegistrySnapshot current, String scope, Set<String> allowed) {
        List<FunctionTool> raw = rawToolSpecs(current, scope, allowed);
        List<FunctionTool> visible = new ArrayList<>(injector.inject(raw));
        if (allowed == null || current.bindings().isEmpty()) {
            current.bindings().forEach((key, binding) -> {
                if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect()) {
                    binding.tool().filter(tool -> visible.stream().noneMatch(t -> t.name().equals(tool.name())))
                            .ifPresent(visible::add);
                }
            });
        }
        return ToolSchemaCompactor.compact(visible);
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt) {
        return requestTools(scope, builtins, defaultPrompt, null);
    }

    /**
     * @param explicitSkill when set (single-skill workspace/evaluation), pins the selected skill;
     *                      full-path calls leave it null and use deterministic routing.
     */
    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt,
                                     String explicitSkill) {
        if (!Set.of("llm", "chat").contains(scope)) throw new IllegalArgumentException("unknown scope");
        var fixed = List.copyOf(builtins);
        return new ToolProvider() {
            private List<FunctionTool> combineLegacy(RegistrySnapshot current) {
                List<FunctionTool> result = new ArrayList<>(fixed);
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, ""))) {
                        var suppressed = binding.suppressedBuiltins();
                        result.removeIf(tool -> suppressed.contains(tool.name()));
                    }
                });
                result.addAll(specs(current, scope, null));
                return result;
            }
            /** System route keeps only trusted builtins and capability facades, never configurable skill tools. */
            private List<FunctionTool> combineSystem(RegistrySnapshot current) {
                List<FunctionTool> result = new ArrayList<>(fixed);
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, ""))) {
                        var suppressed = binding.suppressedBuiltins();
                        result.removeIf(tool -> suppressed.contains(tool.name()));
                        if (binding.alwaysDirect()) {
                            binding.tool().filter(tool -> result.stream().noneMatch(t -> t.name().equals(tool.name())))
                                    .ifPresent(result::add);
                        }
                    }
                });
                return ToolSchemaCompactor.compact(result);
            }
            private Set<String> systemAllowed(RegistrySnapshot current) {
                Set<String> result = new LinkedHashSet<>();
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect()) {
                        String source = current.bindingSource(key);
                        String tool = key.substring(ownerKey(scope, "").length());
                        if (source != null) result.add(source + "/" + tool);
                    }
                });
                return result;
            }
            @Override public List<FunctionTool> enabledTools() {
                var current = snapshot;
                if (!current.managed()) return combineLegacy(current);
                if ("llm".equals(scope)) {
                    var available = availableTools(current, scope);
                    Set<String> keys = new LinkedHashSet<>();
                    for (var grant : current.platform().grants()) if (grant != null)
                        for (var ref : grant.tools()) if (available.containsKey(ref.key())) keys.add(ref.key());
                    return specs(current, scope, keys);
                }
                var available = availableTools(current, scope);
                Set<String> keys = new LinkedHashSet<>(available.keySet());
                List<FunctionTool> chatTools = new ArrayList<>(fixed);
                for (var tool : specs(current, scope, keys))
                    if (chatTools.stream().noneMatch(t -> t.name().equals(tool.name()))) chatTools.add(tool);
                return chatTools;
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused) {
                return open(ignored, unused, null);
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused,
                                          ToolCapability.Invocation invocation) {
                return open(ignored, unused, invocation, null, null);
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused,
                                          ToolCapability.Invocation invocation, String input, SessionContext context) {
                RegistrySnapshot current;
                RegistrySnapshot.Lease lease;
                synchronized (publication) {
                    current = snapshot;
                    lease = current.acquire();
                }
                try {
                    String prompt;
                    List<FunctionTool> visible;
                    Set<String> allowed;
                    SkillRouter.Decision decision;
                    String selectedRange = SkillRouter.RANGE_NONE;
                    String selectedSkill = "";
                    if (!current.managed()) {
                        prompt = "chat".equals(scope) ? current.chatSystemPrompt() : current.systemPrompt();
                        visible = combineLegacy(current);
                        allowed = null;
                        decision = null;
                    } else if ("chat".equals(scope)) {
                        var assembled = assembleChat(current, defaultPrompt);
                        prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                        List<FunctionTool> combined = new ArrayList<>(fixed);
                        for (var tool : assembled.tools())
                            if (combined.stream().noneMatch(t -> t.name().equals(tool.name()))) combined.add(tool);
                        visible = applyInjector(current, combined);
                        allowed = Set.copyOf(assembled.allowedKeys());
                        decision = assembled.decision();
                        selectedRange = assembled.range();
                        selectedSkill = assembled.skillId();
                    } else {
                        var assembled = assembleBusiness(current, input, context, defaultPrompt, explicitSkill);
                        decision = assembled.decision();
                        selectedRange = assembled.range();
                        selectedSkill = assembled.skillId();
                        if (decision.kind() == SkillRouter.Kind.SYSTEM) {
                            prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                            visible = combineSystem(current);
                            allowed = systemAllowed(current);
                            if (invocation != null && invocation.requestedSystemTool().isPresent()) {
                                String requested = invocation.requestedSystemTool().orElseThrow();
                                visible = visible.stream().filter(t -> requested.equals(t.name())).toList();
                                allowed = allowed.stream().filter(key -> key.endsWith("/" + requested))
                                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                            }
                        } else {
                            prompt = assembled.prompt().isBlank() ? defaultPrompt : assembled.prompt();
                            visible = applyInjector(current, assembled.tools());
                            allowed = Set.copyOf(assembled.allowedKeys());
                        }
                    }
                    final String fixedPrompt = prompt == null ? (defaultPrompt == null ? "" : defaultPrompt) : prompt;
                    final Set<String> fixedAllowed = allowed;
                    final SkillRouter.Decision fixedDecision = decision;
                    final String fixedRange = selectedRange;
                    final String fixedSkill = selectedSkill;
                    var executor = McpToolExecutor.traced((name, args, trace) -> {
                        try (var worker = lease.retain()) {
                            return dispatch(current, scope, name, args, trace, invocation, fixedAllowed,
                                    fixedRange, fixedSkill);
                        }
                    });
                    return new Request(visible, executor, fixedPrompt.isBlank() && defaultPrompt != null
                            ? defaultPrompt : fixedPrompt, lease::close,
                            fixedDecision != null && "llm".equals(scope) ? 0.0 : null);
                } catch (RuntimeException | Error e) {
                    lease.close();
                    throw e;
                }
            }
        };
    }

    private List<FunctionTool> applyInjector(RegistrySnapshot current, List<FunctionTool> selected) {
        // Filtering happens before the dynamic injector; the selector only sees this list.
        return ToolSchemaCompactor.compact(injector.inject(List.copyOf(selected)));
    }

    private SkillRequestAssembler.Request assembleChat(RegistrySnapshot current, String defaultPrompt) {
        var platform = current.platform();
        var available = availableTools(current, "chat");
        return SkillRequestAssembler.assemble("chat", "", null, platform.businessPrompt(), platform.chatPrompt(),
                defaultPrompt, platform.skills(), platform.routes(), platform.grants(), platform.chatSources(), available);
    }

    private SkillRequestAssembler.Request assembleBusiness(RegistrySnapshot current, String input,
                                                            SessionContext context, String defaultPrompt,
                                                            String explicitSkill) {
        var platform = current.platform();
        var available = availableTools(current, "llm");
        var routeContext = routeContext(current, input, context, explicitSkill);
        return SkillRequestAssembler.assemble("llm", input == null ? "" : input, routeContext,
                platform.businessPrompt(), "", defaultPrompt, platform.skills(), platform.routes(),
                platform.grants(), platform.sources(), available);
    }

    private static SkillRouter.Context routeContext(RegistrySnapshot current, String input,
                                                    SessionContext context, String explicitSkill) {
        if (context != null && context.attrs().get(SkillRequestAssembler.ROUTE_CONTEXT_ATTR) instanceof SkillRouter.Context c)
            return c;
        String conversation = "";
        String previousConversation = "";
        String previousInput = "";
        if (context != null) {
            Object conv = context.attrs().get("conversationId");
            conversation = conv != null ? String.valueOf(conv) : Objects.toString(context.sessionId(), "");
            previousConversation = conversation;
            if (context.attrs().get(RequestMemory.FIELD) instanceof RequestMemory memory) {
                previousConversation = memory.conversationId();
                if (!memory.turns().isEmpty()) previousInput = memory.turns().get(memory.turns().size() - 1).userText();
            } else {
                var turn = TurnContext.from(context);
                if (turn != null && !turn.history().isEmpty())
                    previousInput = turn.history().get(turn.history().size() - 1).user();
            }
        }
        String previousRange = "";
        if (!previousInput.isBlank()) {
            var matchers = SkillRoutingPolicy.fromManifest(current.platform().skills(), current.platform().routes());
            var prior = SkillRoutingPolicy.route(previousInput, new SkillRouter.Context(previousConversation,
                    previousConversation, "", false, "", false, false, null, null, List.of()), matchers);
            previousRange = prior.business() ? prior.range() : "";
        }
        boolean contextValid = !previousInput.isBlank() && !conversation.isBlank()
                && conversation.equals(previousConversation);
        String explicitRange = null;
        String skillId = explicitSkill != null && !explicitSkill.isBlank() ? explicitSkill : null;
        if (skillId == null && context != null) {
            Object attr = context.attrs().get("explicitSkillId");
            if (attr == null) attr = context.attrs().get("skillId");
            if (attr != null && !String.valueOf(attr).isBlank()) skillId = String.valueOf(attr);
        }
        if (skillId != null) {
            var skill = current.platform().skill(skillId).orElse(null);
            if (skill != null) explicitRange = skill.range();
        }
        if (explicitRange == null && context != null) {
            Object attr = context.attrs().get("explicitRange");
            if (attr == null) attr = context.attrs().get("skillRange");
            if (attr != null && SkillRouter.isSupportedRange(String.valueOf(attr)))
                explicitRange = SkillRouter.normalizeRange(String.valueOf(attr));
        }
        var invocation = ToolCapability.Invocation.from(context);
        boolean chatEvent = context != null && Boolean.TRUE.equals(context.attrs().get("chatEvent"));
        return new SkillRouter.Context(conversation, previousConversation, previousRange, contextValid,
                previousInput, invocation != null && invocation.requestedSystemTool().isPresent(),
                chatEvent, explicitRange, skillId, List.of());
    }

    private static Map<String, FunctionTool> availableTools(RegistrySnapshot current, String scope) {
        Map<String, FunctionTool> result = new LinkedHashMap<>();
        if (!current.managed()) return result;
        var sources = "chat".equals(scope) ? current.platform().chatSources() : current.platform().sources();
        for (var source : sources) {
            if (!source.connected() || !scope.equals(source.scope())) continue;
            if (DeviceActionCatalog.KIND.equals(source.effectiveKind())) {
                for (var tool : source.tools()) {
                    String key = source.id() + "/" + tool.name();
                    if (current.driftedTools().contains(key)) continue;
                    if (!DeviceActionCatalog.matches(source.id(), tool)) continue;
                    result.put(key, tool);
                }
                continue;
            }
            var session = current.sessions().get(source.id());
            if (session == null) continue;
            for (var tool : source.tools()) {
                String key = source.id() + "/" + tool.name();
                if (current.driftedTools().contains(key)) continue;
                var discovered = session.tools().get(tool.name());
                if (discovered == null) continue;
                if (!Objects.equals(discovered.description(), tool.description())
                        || !Objects.equals(discovered.parametersJson(), tool.parametersJson())) continue;
                result.put(key, tool);
            }
        }
        return result;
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
        var key = ownerKey(scope, name);
        var bound = current.bindings().get(key);
        var owner = current.toolOwners().get(key);
        String ownerSource = bound != null ? current.bindingSource(key)
                : owner == null ? null : sourceIdOf(current, owner);
        if (bound == null && owner == null && allowed != null) {
            // Managed business skills may explicitly grant read-only MCP tools hidden from
            // unscoped/system paths by a capability facade (e.g. NavigationCapability).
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
        if (ownerSource != null && revokedConnections.contains(ownerSource)) {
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
            if (bound == null) return owner.callTool(name, args, trace.stages());
            return invocation == null ? bound.execute(args, trace)
                    : invocation.execute(bound, current.version(), args, trace);
        } catch (McpToolException error) {
            throw error;
        } catch (ToolFailure error) {
            throw new McpToolException(error.getMessage(), error);
        }
    }

    private static String sourceIdOf(RegistrySnapshot current, McpToolSession owner) {
        for (var entry : current.sessions().entrySet()) {
            if (entry.getValue() == owner) return entry.getKey();
        }
        return null;
    }

    private String searchTools(RegistrySnapshot current, String scope, String argumentsJson, Set<String> allowed) {
        try {
            String query = JSON.readTree(argumentsJson).path("query").asText("").toLowerCase();
            List<FunctionTool> all = rawToolSpecs(current, scope, allowed);
            List<FunctionTool> matched = all.stream()
                    .filter(tool -> query.isBlank()
                            || query.contains(tool.name().toLowerCase())
                            || containsQueryTerm(query, tool.description().toLowerCase()))
                    .limit(SELECTOR_RESULT_LIMIT)
                    .map(ToolSchemaCompactor::compact)
                    .toList();
            if (matched.isEmpty()) {
                matched = all.stream().limit(SELECTOR_RESULT_LIMIT)
                        .map(ToolSchemaCompactor::compact).toList();
            }
            List<Map<String, Object>> result = matched.stream().map(tool -> Map.<String, Object>of(
                    "name", tool.name(),
                    "description", tool.description(),
                    "parameters", parseJson(tool.parametersJson()))).toList();
            return JSON.writeValueAsString(result);
        } catch (Exception e) {
            throw new McpToolException("invalid mcp_tools_get arguments: " + e.getMessage());
        }
    }

    private List<FunctionTool> rawToolSpecs(RegistrySnapshot current, String scope, Set<String> allowed) {
        List<FunctionTool> all = new ArrayList<>();
        if (current.managed() && "llm".equals(scope) && !current.platform().skills().isEmpty()) {
            // Managed business requests expose only declared, verified, authorized tools.
            var available = availableTools(current, scope);
            Set<String> seen = new LinkedHashSet<>();
            for (var entry : available.entrySet()) {
                if (allowed != null && !allowed.contains(entry.getKey())) continue;
                String name = entry.getValue().name();
                if (!seen.add(name)) continue;
                all.add(entry.getValue());
            }
            if (allowed == null) {
                // System routes keep capability facades, but never undeclared MCP tools.
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect())
                        binding.tool().ifPresent(all::add);
                });
            }
            return all;
        }
        if (current.managed() && "chat".equals(scope)) {
            var available = availableTools(current, scope);
            Set<String> seen = new LinkedHashSet<>();
            for (var entry : available.entrySet()) {
                if (allowed != null && !allowed.contains(entry.getKey())) continue;
                if (seen.add(entry.getValue().name())) all.add(entry.getValue());
            }
            current.bindings().forEach((key, binding) -> {
                if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect())
                    binding.tool().filter(tool -> seen.add(tool.name())).ifPresent(all::add);
            });
            return all;
        }
        for (var session : current.sessions().values()) {
            if (!scope.equals(session.scope())) continue;
            for (var tool : session.tools().values()) {
                if (current.toolOwners().get(ownerKey(scope, tool.name())) == session) all.add(tool);
            }
        }
        current.bindings().forEach((key, binding) -> {
            if (key.startsWith(ownerKey(scope, ""))) binding.tool().ifPresent(all::add);
        });
        return all;
    }

    private static boolean containsQueryTerm(String query, String description) {
        for (String term : query.split("[\\s,，。！？?]+")) {
            if (term.length() >= 2 && description.contains(term)) return true;
        }
        return false;
    }

    private static Object parseJson(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String ownerKey(String scope, String toolName) {
        return scope + "\u0000" + toolName;
    }

    public long lastRefreshMs() {
        return snapshot.createdAtMs();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        scheduler.shutdownNow();
        RegistrySnapshot previous = snapshot;
        synchronized (publication) {
            snapshot = RegistrySnapshot.empty();
            installed = List.of();
            lastRefreshStatus = "closed";
        }
        retire(previous, Map.of());
    }
}
