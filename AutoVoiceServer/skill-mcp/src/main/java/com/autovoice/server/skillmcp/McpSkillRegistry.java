package com.autovoice.server.skillmcp;

import com.autovoice.server.agentloop.ToolSchemaCompactor;
import com.autovoice.server.contracts.FunctionTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.autovoice.server.contracts.NavigationRoutePreview;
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
 * 会话（SegmentPipeline）零感知：每次直接用当前快照。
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
    private final PlaceSearch placeSearch;
    private final java.util.function.Function<SkillConfig, AmapRoutePreview> mapFactory;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "skill-registry");
        t.setDaemon(true);
        return t;
    });

    /** D11a:运行时配置快照(连接+归属+导航门面+两个 prompt)一次性原子发布。 */
    private volatile RegistrySnapshot snapshot = RegistrySnapshot.empty();

    private Map<String, McpToolSession> sessions() {
        return snapshot.sessions();
    }
    /** 不可被外部 skill 覆盖的内置终局工具。 */
    private static final Set<String> RESERVED_TOOL_NAMES = Set.of("car_control", "navigate", "exit_dialogue", "exit_chat",
            NavigationToolFacade.NAME, SelectorToolInjector.GET, SelectorToolInjector.EXECUTE);
    /** 刷新时原子替换的域内唯一工具路由；不同模型域可安全复用同一工具名。 */
    private Map<String, McpToolSession> toolOwners() {
        return snapshot.toolOwners();
    }
    /** 高德低层搜索 + 地理编码聚合成的一次导航解析调用。 */
    private NavigationToolFacade navigationFacade() {
        return snapshot.navigationFacade();
    }

    /** 当前快照(请求可持有该版本作为租约;版本单调递增)。 */
    public RegistrySnapshot currentSnapshot() {
        return snapshot;
    }

    public boolean routePreviewAvailable() {
        return snapshot.routePreview() != null;
    }

    public com.autovoice.server.contracts.SessionContext enrichLocation(
            com.autovoice.server.contracts.SessionContext context, long deadlineNanos) {
        var location = com.autovoice.server.contracts.RequestLocation.from(context);
        AmapRoutePreview planner = snapshot.routePreview();
        String requestId = context.attrs().get("requestId") instanceof String id && id.matches("[A-Za-z0-9_-]{1,96}")
                ? id : "unavailable";
        if (location != null && planner == null) LOG.info("amap_location requestId={} stage=provider_unavailable", requestId);
        return location == null || planner == null ? context
                : com.autovoice.server.contracts.RequestLocation.attach(context, planner.enrichLocation(location, deadlineNanos, requestId));
    }

    public NavigationRoutePreview.Result previewRoutes(NavigationRoutePreview.Request request) {
        AmapRoutePreview planner = snapshot.routePreview();
        return planner == null
                ? NavigationRoutePreview.Result.failure(request.operationId(), NavigationRoutePreview.Status.UNAVAILABLE)
                : planner.preview(request);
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
        this(client, injector, promptStore, chatPromptStore, pollMs, connectTimeoutMs, sessionFactory, null);
    }

    @FunctionalInterface
    public interface PlaceSearch {
        String search(String toolName, String argumentsJson, BiFunction<String, String, String> mapCaller);
    }

    public McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                            SystemPromptStore promptStore, ChatSystemPromptStore chatPromptStore,
                            long pollMs, long connectTimeoutMs,
                            BiFunction<SkillConfig, Long, McpToolSession> sessionFactory, PlaceSearch placeSearch) {
        this(client, injector, promptStore, chatPromptStore, pollMs, connectTimeoutMs,
                sessionFactory, placeSearch, AmapRoutePreview::from);
    }

    McpSkillRegistry(SkillPlatformClient client, ToolInjector injector,
                    SystemPromptStore promptStore, ChatSystemPromptStore chatPromptStore,
                    long pollMs, long connectTimeoutMs,
                    BiFunction<SkillConfig, Long, McpToolSession> sessionFactory, PlaceSearch placeSearch,
                    java.util.function.Function<SkillConfig, AmapRoutePreview> mapFactory) {
        this.client = client;
        this.injector = injector;
        this.promptStore = promptStore;
        this.chatPromptStore = chatPromptStore;
        this.pollMs = pollMs < 1 ? 600_000 : pollMs;
        this.connectTimeoutMs = connectTimeoutMs < 1 ? 5_000 : connectTimeoutMs;
        this.sessionFactory = sessionFactory;
        this.placeSearch = placeSearch;
        this.mapFactory = mapFactory;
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
            refreshInternal();
        } catch (RuntimeException e) {
            // 顶层守卫：任何未预期异常都不能穿透到 scheduleWithFixedDelay（ScheduledExecutor
            // 会静默取消后续轮询）；保留旧快照继续服务
            LOG.warn("skill registry refresh failed, keep {} sessions", sessions().size(), e);
        }
    }

    private void refreshInternal() {
        List<SkillConfig> configs;
        try {
            configs = client.fetchEnabled();
        } catch (IOException e) {
            LOG.warn("skill platform pull failed, keep {} sessions", sessions().size(), e);
            return; // 平台不可达：保留旧快照
        }
        Map<String, McpToolSession> next = new LinkedHashMap<>();
        Map<String, McpToolSession> nextOwners = new LinkedHashMap<>();
        for (SkillConfig cfg : configs) {
            try {
                McpToolSession s = sessionFactory.apply(cfg, connectTimeoutMs);
                for (String toolName : s.tools().keySet()) {
                    if (RESERVED_TOOL_NAMES.contains(toolName)) {
                        closeAll(next.values());
                        s.close();
                        LOG.warn("skill registry refresh rejected: skill {} uses reserved tool {}",
                                cfg.id(), toolName);
                        return;
                    }
                    McpToolSession owner = nextOwners.putIfAbsent(ownerKey(s.scope(), toolName), s);
                    if (owner != null) {
                        closeAll(next.values());
                        s.close();
                        LOG.warn("skill registry refresh rejected: duplicate {} tool {} in skills {} and {}",
                                s.scope(), toolName, owner.skillId(), cfg.id());
                        return;
                    }
                }
                next.put(cfg.id(), s);
            } catch (RuntimeException e) {
                LOG.warn("skill {} mcp connect failed, skip", cfg.id(), e);
            }
        }
        // D11a:prompt 先取(与新连接同属一个候选版本),再一次性原子发布快照——
        // 请求不会看到"旧 schema 配新 prompt"的混合版本
        String prompt = client.fetchSystemPrompt();
        String chatPrompt = client.fetchChatSystemPrompt();
        RegistrySnapshot previous = snapshot;
        AmapRoutePreview map = configs.stream().map(mapFactory).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        RegistrySnapshot candidate = new RegistrySnapshot(
                previous.version() + 1,
                next,
                nextOwners,
                next.values().stream()
                        .filter(s -> "llm".equals(s.scope()))
                        .filter(s -> "amap-maps".equals(s.skillId()))
                        .filter(NavigationToolFacade::supports)
                        .findFirst().map(s -> new NavigationToolFacade(s.tools(),
                                (name, args) -> callSourceTool(s, name, args, map), placeSearch == null)).orElse(null),
                map,
                prompt != null ? prompt : previous.systemPrompt(),
                chatPrompt != null ? chatPrompt : previous.chatSystemPrompt(),
                System.currentTimeMillis());
        snapshot = candidate; // 原子发布:此后新请求看到完整新版本
        retireWhenIdle(previous, next);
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
                candidate.version(), next.size(), candidate.toolCount());
    }

    /**
     * D11b:旧快照连接延迟退役——有活跃租约时等最后一个租约释放后关闭;
     * 无租约(常见路径)时立即关闭,与历史行为一致。
     */
    private void retireWhenIdle(RegistrySnapshot previous, Map<String, McpToolSession> next) {
        Runnable retire = () -> {
            for (McpToolSession session : previous.sessions().values()) {
                if (!next.containsValue(session)) {
                    session.close();
                }
            }
        };
        if (previous.isIdle()) {
            retire.run();
            return;
        }
        // 有请求正在使用旧版本:等租约释放(轮询间隔 50ms,退役最多延迟到请求结束)
        scheduler.schedule(() -> {
            if (previous.isIdle()) {
                retire.run();
            } else {
                retireWhenIdle(previous, next);
            }
        }, 50, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** D11b:为当前版本取租约(请求开始时调用,结束时 close)。 */
    public AutoCloseable lease() {
        return snapshot.acquire();
    }

    /** 注入 LLM 的工具列表（经注入策略，含分级）。 */
    public List<FunctionTool> enabledToolSpecs() {
        return enabledToolSpecs("llm");
    }

    /** 仅注入分配给 S2S 闲聊域的 Skill；业务工具不会泄漏给 Qwen。 */
    public List<FunctionTool> enabledChatToolSpecs() {
        return enabledToolSpecs("chat");
    }

    private List<FunctionTool> enabledToolSpecs(String scope) {
        return ToolSchemaCompactor.compact(injector.inject(rawToolSpecs(scope)));
    }

    /** 按工具名路由到所属 session 执行；未知工具抛 McpToolException。 */
    public String callTool(String toolName, String argumentsJson) {
        return callTool("llm", toolName, argumentsJson);
    }

    /** Explicit trace propagation; no global or thread-local request identity. */
    public String callToolWithTrace(String toolName,String argumentsJson,
                                   com.autovoice.server.contracts.NavigationTrace trace) {
        NavigationToolFacade facade=navigationFacade();
        if (NavigationToolFacade.NAME.equals(toolName) && facade!=null) return facade.resolve(argumentsJson,trace);
        if (SelectorToolInjector.EXECUTE.equals(toolName)) return executeSelectedTool("llm",argumentsJson,trace);
        return callTool(toolName,argumentsJson);
    }

    /** 按模型域执行工具；即使模型伪造工具名，也不能越权调用另一域的 Skill。 */
    public String callTool(String scope, String toolName, String argumentsJson) {
        RegistrySnapshot current = snapshot;
        String normalizedScope = "chat".equals(scope) ? "chat" : "llm";
        NavigationToolFacade facade = "llm".equals(normalizedScope) ? current.navigationFacade() : null;
        if (NavigationToolFacade.NAME.equals(toolName) && facade != null) {
            return facade.resolve(argumentsJson);
        }
        if (SelectorToolInjector.GET.equals(toolName)) return searchTools(normalizedScope, argumentsJson);
        if (SelectorToolInjector.EXECUTE.equals(toolName)) {
            return executeSelectedTool(normalizedScope, argumentsJson);
        }
        McpToolSession owner = current.toolOwners().get(ownerKey(normalizedScope, toolName));
        if (owner != null) {
            return callSourceTool(owner, toolName, argumentsJson, current.routePreview());
        }
        throw new McpToolException("no " + normalizedScope + " skill owns tool: " + toolName);
    }

    private String searchTools(String scope, String argumentsJson) {
        try {
            String query = JSON.readTree(argumentsJson).path("query").asText("").toLowerCase();
            List<FunctionTool> all = rawToolSpecs(scope);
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

    private String executeSelectedTool(String scope, String argumentsJson) {
        return executeSelectedTool(scope,argumentsJson,com.autovoice.server.contracts.NavigationTrace.NONE);
    }
    private String executeSelectedTool(String scope,String argumentsJson,com.autovoice.server.contracts.NavigationTrace trace) {
        try {
            RegistrySnapshot current = snapshot;
            JsonNode args = JSON.readTree(argumentsJson);
            String name = args.path("name").asText("");
            JsonNode actual = args.path("arguments");
            if (name.isBlank() || !actual.isObject()) {
                throw new IllegalArgumentException("name and object arguments are required");
            }
            NavigationToolFacade facade = "llm".equals(scope) ? current.navigationFacade() : null;
            if (NavigationToolFacade.NAME.equals(name) && facade != null) {
                return facade.resolve(JSON.writeValueAsString(actual),trace);
            }
            // 只允许真实 MCP 工具，禁止 meta 工具递归调用自身。
            McpToolSession owner = current.toolOwners().get(ownerKey(scope, name));
            if (owner == null) {
                throw new McpToolException("no " + scope + " skill owns tool: " + name);
            }
            // The selector is only a routing facade. It must not turn its own approved-operation
            // marker into a bypass for an unknown or mutating target tool.
            FunctionTool selected = owner.tools().get(name);
            if (selected == null || !selected.executionTraits().readOnly()) {
                throw new McpToolException("selected tool is not approved read-only: " + name);
            }
            return callSourceTool(owner, name, JSON.writeValueAsString(actual), current.routePreview());
        } catch (McpToolException e) {
            throw e;
        } catch (Exception e) {
            throw new McpToolException("invalid mcp_tools_execute arguments: " + e.getMessage());
        }
    }

    private List<FunctionTool> rawToolSpecs(String scope) {
        List<FunctionTool> all = new ArrayList<>();
        NavigationToolFacade facade = "llm".equals(scope) ? navigationFacade() : null;
        for (McpToolSession session : sessions().values()) {
            if (!scope.equals(session.scope())) continue;
            for (FunctionTool tool : session.tools().values()) {
                if (facade != null && "amap-maps".equals(session.skillId())
                        && NavigationToolFacade.isSourceTool(tool.name())) continue;
                all.add(tool);
            }
        }
        if (facade != null) all.add(NavigationToolFacade.TOOL);
        return all;
    }

    /** Replace only POI discovery in the business map skill; coordinates still come from maps. */
    private String callSourceTool(McpToolSession owner, String name, String argumentsJson, AmapRoutePreview map) {
        if (placeSearch != null && "llm".equals(owner.scope()) && "amap-maps".equals(owner.skillId())) {
            if ("maps_geo".equals(name) && map != null) return map.geocode(argumentsJson);
            if ("maps_text_search".equals(name) || "maps_around_search".equals(name))
                return placeSearch.search(name, argumentsJson, owner::callTool);
        }
        return owner.callTool(name, argumentsJson);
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
    public void close() {
        scheduler.shutdownNow();
        closeAll(sessions().values());
        snapshot = RegistrySnapshot.empty();
    }

    private static void closeAll(Iterable<McpToolSession> values) {
        for (McpToolSession s : values) s.close();
    }
}
