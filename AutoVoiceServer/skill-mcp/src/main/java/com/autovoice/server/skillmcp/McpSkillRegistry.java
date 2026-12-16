package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.ContentSafetyPolicy;
import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.ToolCapability;
import com.autovoice.server.contracts.ToolProvider;
import com.autovoice.server.contracts.ToolExecutor;
import com.autovoice.server.contracts.ToolFailure;
import com.autovoice.server.contracts.ToolCallTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    /** No endpoint, authentication, transport or mutable sessions leave the registry. */
    public record InstalledSource(String id, long revision, String scope, List<String> declarations,
                                  List<FunctionTool> tools, boolean connected) {}
    public record RuntimeState(long version, long createdAtMs, String status, String systemPrompt,
                               List<InstalledSource> sources, List<ToolCapability> capabilities,
                               Map<String,ToolCapability.Binding> bound) {}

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
        this.safety = java.util.Objects.requireNonNull(safety);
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
        Map<String, McpToolSession> next = new LinkedHashMap<>();
        Map<String, McpToolSession> nextOwners = new LinkedHashMap<>();
        Map<String, ToolCapability.Binding> bindings = new LinkedHashMap<>();
        RegistrySnapshot previous = snapshot;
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
                    var bound = provider.bind(cfg.mcpUrl(), tools, (name, args) -> {
                        if (!tools.containsKey(name)) throw new McpToolException("undeclared source tool " + name);
                        return session.callTool(name, args);
                    });
                    String key = ownerKey(scope, provider.toolName());
                    if (RESERVED_TOOL_NAMES.contains(provider.toolName()) || bindings.putIfAbsent(key, bound) != null
                            || bound.tool().filter(tool -> !tool.name().equals(provider.toolName())).isPresent())
                        throw new IllegalArgumentException("invalid capability binding " + provider.name());
                    for (String hidden : bound.internalTools()) nextOwners.remove(ownerKey(scope, hidden), session);
                }
            }
            prompt = client.fetchSystemPrompt();
            chatPrompt = client.fetchChatSystemPrompt();
            var candidate = new RegistrySnapshot(previous.version() + 1, next, nextOwners, bindings,
                    prompt != null ? prompt : previous.systemPrompt(),
                    chatPrompt != null ? chatPrompt : previous.chatSystemPrompt(), System.currentTimeMillis());
            var projection = configs.stream().filter(SkillConfig::enabled)
                    .filter(c -> "llm".equals(c.normalizedScope())).map(c -> {
                        var session = next.get(c.id());
                        return new InstalledSource(c.id(), c.updatedAt(), c.normalizedScope(), c.capabilities(),
                                session == null ? List.of() : List.copyOf(session.tools().values()), session != null);
                    }).toList();
            synchronized (publication) {
                snapshot = candidate;
                installed = projection;
                lastRefreshStatus = prompt == null || projection.stream().anyMatch(s -> !s.connected())
                        ? "degraded" : "ok";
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

    private static void retire(RegistrySnapshot previous, Map<String,McpToolSession> next) {
        var retiring = previous.sessions().values().stream().filter(s -> !next.containsValue(s)).toList();
        if (!previous.isIdle()) LOG.info("deferring retirement of {} sessions for v{}", retiring.size(), previous.version());
        previous.retire(() -> retiring.forEach(McpToolSession::close));
    }

    public RegistrySnapshot.Lease lease() {
        synchronized (publication) { return snapshot.acquire(); }
    }

    public List<FunctionTool> enabledToolSpecs() { return specs(snapshot, "llm"); }
    public List<FunctionTool> enabledChatToolSpecs() { return specs(snapshot, "chat"); }

    private List<FunctionTool> specs(RegistrySnapshot current, String scope) {
        List<FunctionTool> visible = new ArrayList<>(injector.inject(rawToolSpecs(current, scope)));
        current.bindings().forEach((key, binding) -> {
            if (key.startsWith(ownerKey(scope, "")) && binding.alwaysDirect()) {
                binding.tool().filter(tool -> visible.stream().noneMatch(t -> t.name().equals(tool.name())))
                        .ifPresent(visible::add);
            }
        });
        return ToolSchemaCompactor.compact(visible);
    }

    public ToolProvider requestTools(String scope, List<FunctionTool> builtins, String defaultPrompt) {
        if (!Set.of("llm", "chat").contains(scope)) throw new IllegalArgumentException("unknown scope");
        var fixed = List.copyOf(builtins);
        return new ToolProvider() {
            private List<FunctionTool> combine(RegistrySnapshot current) {
                List<FunctionTool> result = new ArrayList<>(fixed);
                current.bindings().forEach((key, binding) -> {
                    if (key.startsWith(ownerKey(scope, ""))) {
                        var suppressed = binding.suppressedBuiltins();
                        result.removeIf(tool -> suppressed.contains(tool.name()));
                    }
                });
                result.addAll(specs(current, scope));
                return result;
            }
            @Override public List<FunctionTool> enabledTools() { return combine(snapshot); }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused) {
                return open(ignored, unused, null);
            }
            @Override public Request open(ToolExecutor ignored, java.util.function.Supplier<String> unused,
                                          ToolCapability.Invocation invocation) {
                RegistrySnapshot current;
                RegistrySnapshot.Lease lease;
                synchronized (publication) {
                    current = snapshot;
                    lease = current.acquire();
                }
                try {
                    String prompt = "chat".equals(scope) ? current.chatSystemPrompt() : current.systemPrompt();
                    var executor = McpToolExecutor.traced((name, args, trace) -> {
                        try (var worker = lease.retain()) {
                            return dispatch(current, scope, name, args, trace, invocation);
                        }
                    });
                    return new Request(combine(current), executor, prompt.isBlank() ? defaultPrompt : prompt, lease::close);
                } catch (RuntimeException | Error e) {
                    lease.close();
                    throw e;
                }
            }
        };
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
        try (lease) { return dispatch(current, scope, name, args, trace, null); }
    }

    private String dispatch(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                            ToolCapability.Invocation invocation) {
        if ("chat".equals(scope)) return execute(current, scope, name, args, trace, invocation);
        safety.check("mcp-name", name);
        safety.check("mcp-arguments", args);
        String value = execute(current, scope, name, args, trace, invocation);
        safety.check("mcp-result", value);
        return value;
    }

    private String execute(RegistrySnapshot current, String scope, String name, String args, ToolCallTrace trace,
                           ToolCapability.Invocation invocation) {
        if (SelectorToolInjector.GET.equals(name)) return searchTools(current, scope, args);
        boolean selected = SelectorToolInjector.EXECUTE.equals(name);
        if (selected) {
            try {
                JsonNode request = JSON.readTree(args);
                name = request.path("name").asText("");
                if (name.isBlank() || !request.path("arguments").isObject()) throw new IllegalArgumentException();
                args = request.path("arguments").toString();
            } catch (Exception e) {
                throw new McpToolException("invalid mcp_tools_execute arguments", e);
            }
        }
        var key = ownerKey(scope, name);
        var bound = current.bindings().get(key);
        var owner = current.toolOwners().get(key);
        FunctionTool tool = bound != null ? bound.tool().orElse(null) : owner == null ? null : owner.tools().get(name);
        if (tool == null) throw new McpToolException("no " + scope + " skill owns tool: " + name);
        if (selected && !tool.executionTraits().readOnly())
            throw new McpToolException("selected tool is not approved read-only: " + name);
        try {
            if (bound == null) return owner.callTool(name, args);
            return invocation == null ? bound.execute(args, trace)
                    : invocation.execute(bound, current.version(), args, trace);
        } catch (McpToolException error) {
            throw error;
        } catch (ToolFailure error) {
            throw new McpToolException(error.getMessage(), error);
        }
    }

    private String searchTools(RegistrySnapshot current, String scope, String argumentsJson) {
        try {
            String query = JSON.readTree(argumentsJson).path("query").asText("").toLowerCase();
            List<FunctionTool> all = rawToolSpecs(current, scope);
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

    private List<FunctionTool> rawToolSpecs(RegistrySnapshot current, String scope) {
        List<FunctionTool> all = new ArrayList<>();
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
