package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.agentloop.ReadTurn.FailureKind;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 单个 skill 的 MCP 会话：SDK streamable HTTP 客户端（认证头经 httpRequestCustomizer
 * 每请求注入）+ list_tools 自动发现 + toolsJson 勾选过滤。
 */
public final class McpToolSession implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(McpToolSession.class);
    /** D14a:秘密引用解析(环境变量/文件;不访问网络)。 */
    private static final com.autovoice.server.contracts.secret.SecretResolver SECRET_RESOLVER =
            new com.autovoice.server.contracts.secret.SecretResolver(System::getenv);

    private final SkillConfig config;
    private volatile CredentialRevocations revocations;

    SkillConfig config() { return config; }

    synchronized void guard(CredentialRevocations policy) {
        if (revocations != null && revocations != policy)
            throw new IllegalArgumentException("session belongs to another registry");
        revocations = policy;
    }

    private void checkCredential() {
        var policy = revocations;
        if (policy != null) policy.check(config);
    }
    private final McpSyncClient client;
    private final Map<String, FunctionTool> tools;
    private final java.util.function.BiFunction<String,String,String> caller;

    McpToolSession(SkillConfig config, McpSyncClient client, Map<String, FunctionTool> tools) {
        this(config, client, tools, null);
    }

    /** A frozen catalog and a single controlled transport. Never initializes an MCP client. */
    public static McpToolSession replay(SkillConfig config, Map<String,FunctionTool> tools,
                                        java.util.function.BiFunction<String,String,String> caller) {
        return new McpToolSession(config, null, tools, java.util.Objects.requireNonNull(caller));
    }

    private McpToolSession(SkillConfig config, McpSyncClient client, Map<String, FunctionTool> tools,
                           java.util.function.BiFunction<String,String,String> caller) {
        this.caller = caller;
        this.config = config;
        this.client = client;
        this.tools = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(tools));
    }

    /** 连接 + initialize + list_tools + 勾选过滤；连接/初始化失败抛 IOException（registry 跳过该 skill）。 */
    public static McpToolSession connect(SkillConfig config, long connectTimeoutMs) throws IOException {
        McpSyncClient c = null;
        try {
            String header = config.authHeader();
            var secret = SECRET_RESOLVER.resolve(config.authValue());
            if (secret.failed() || EndpointCredentials.query(header) && secret.legacyInline())
                throw new IOException("skill " + config.id() + " credential unresolved");
            String url = EndpointCredentials.inject(config.mcpUrl(), header, secret.value());
            var tb = HttpClientStreamableHttpTransport.builder(url)
                    .connectTimeout(Duration.ofMillis(connectTimeoutMs));
            URI uri = URI.create(url);
            // SDK resolves against /mcp by default, losing query and custom paths.
            if (uri.getRawQuery() != null || !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))
                tb.endpoint(url);
            if (!header.isBlank() && !EndpointCredentials.query(header)) {
                if (secret.legacyInline()) LOG.warn("skill {} uses inline credential; migrate to env:/file: reference", config.id());
                tb.httpRequestCustomizer((HttpRequest.Builder b, String method, URI endpoint, String body,
                                          McpTransportContext ctx) -> b.header(header, secret.value()));
            }
            c = McpClient.sync(tb.build())
                    .requestTimeout(Duration.ofMillis(connectTimeoutMs))
                    .clientInfo(McpSchema.Implementation.builder("autovoice-gateway", "1.0").build())
                    .build();
            c.initialize();
        } catch (RuntimeException e) {
            // 连接/初始化失败（连接拒绝、超时、非法 URL 等）：SDK 抛 RuntimeException，
            // 统一转 IOException 并关闭会话 —— registry 据此跳过该 skill，一个坏 skill 不拖垮全部注入
            if (c != null) {
                try {
                    c.closeGracefully();
                } catch (RuntimeException ignored) {
                    // 关闭失败不致命，不覆盖原始错误
                }
            }
            throw new IOException("mcp connect/initialize failed for " + config.id());
        }
        ListToolsResult listed;
        try {
            listed = c.listTools();
        } catch (RuntimeException e) {
            try {
                c.closeGracefully();
            } catch (RuntimeException ignored) {
                // 连接已死时 DELETE 同样会抛：关闭失败不致命，不覆盖原始 list_tools 错误
            }
            throw new IOException("mcp list_tools failed for " + config.id());
        }
        Map<String, ToolSelection> chosen = parseToolsJson(config.toolsJson());
        boolean explicitSelection = !chosen.isEmpty();
        Map<String, FunctionTool> tools = new LinkedHashMap<>();
        for (Tool t : listed.tools()) {
            // 平台保存的是用户明确勾选的工具，而不是 MCP server 的完整工具清单。
            // 因此非空清单中未出现的工具必须视为未启用；只有空清单才兼容旧配置为全选。
            ToolSelection selection = explicitSelection
                    ? chosen.get(t.name())
                    : new ToolSelection(true, ToolExecutionTraits.UNKNOWN);
            if (selection != null && selection.enabled()) {
                // 2.0.0 的 Tool.inputSchema() 返回 Map<String,Object>（非 JsonNode/字符串），
                // writeValueAsString(Map) 同样产出合法 JSON 文本
                String schema = t.inputSchema() == null
                        ? "{\"type\":\"object\"}"
                        : MAPPER.writeValueAsString(t.inputSchema());
                // D04:执行特性来自平台可信清单(toolsJson),MCP 自报 schema 只作参数定义;
                // 未声明特性的工具为 UNKNOWN → 候选阶段被准入拒绝(fail-closed)
                tools.put(t.name(), new FunctionTool(t.name(),
                        t.description() == null ? "" : t.description(), schema, selection.traits()));
            }
        }
        return new McpToolSession(config, c, tools);
    }

    /** 平台勾选清单条目:enabled + 可信执行特性(D04)。 */
    private record ToolSelection(boolean enabled, ToolExecutionTraits traits) {
    }

    /**
     * toolsJson 解析为 {name: ToolSelection};空白/非法 JSON 视为空表(=全选,特性 UNKNOWN)。
     * 条目格式:{@code {"name":"...","enabled":true,"readOnly":true,"parallelSafe":true,
     * "cacheSuccess":true,"approvedOperation":false}},除 name 外均可省略。
     * 非法特性组合(写入工具声明并行/缓存)按 UNKNOWN fail-closed。
     */
    private static Map<String, ToolSelection> parseToolsJson(String toolsJson) {
        Map<String, ToolSelection> out = new LinkedHashMap<>();
        if (toolsJson == null || toolsJson.isBlank()) {
            return out;
        }
        try {
            var arr = MAPPER.readTree(toolsJson);
            if (arr.isArray()) {
                for (var node : arr) {
                    String name = node.path("name").asText("");
                    if (name.isBlank()) {
                        continue;
                    }
                    ToolExecutionTraits traits;
                    try {
                        traits = new ToolExecutionTraits(
                                node.path("readOnly").asBoolean(false),
                                node.path("parallelSafe").asBoolean(false),
                                node.path("cacheSuccess").asBoolean(false),
                                node.path("approvedOperation").asBoolean(false));
                    } catch (IllegalArgumentException e) {
                        traits = ToolExecutionTraits.UNKNOWN; // 非法组合 fail-closed
                    }
                    out.put(name, new ToolSelection(node.path("enabled").asBoolean(false), traits));
                }
            }
        } catch (IOException e) {
            return out; // 非法勾选清单不致命:全选(特性 UNKNOWN)
        }
        return out;
    }

    public String skillId() {
        return config.id();
    }

    public String scope() {
        return config.normalizedScope();
    }

    public Map<String, FunctionTool> tools() {
        return tools;
    }

    /** 调用工具，返回文本结果（content 中 TextContent 拼接）；isError=true 抛 McpToolException。 */
    public String callTool(String name, String argumentsJson) throws McpToolException {
        return callTool(name, argumentsJson, StageGate.OPEN);
    }

    String callTool(String name, String argumentsJson, StageGate gate) {
        CallToolRequest req;
        try {
            // 2.0.0 的 CallToolRequest 构造器为 (String, Map<String,Object>) 或
            // (McpJsonMapper, String, String)，没有 JsonNode/Object 版本；
            // 按 brief 回退指示：readTree 校验 JSON 合法性后 convertValue 转 Map 传入
            req = new CallToolRequest(name,
                    MAPPER.convertValue(MAPPER.readTree(argumentsJson),
                            new TypeReference<Map<String, Object>>() {}));
        } catch (IOException e) {
            throw new McpToolException("tool call arguments invalid: " + argumentsJson, e, FailureKind.INVALID_ARGUMENT);
        } catch (IllegalArgumentException e) {
            // 合法 JSON 但非对象（如 [1,2]）：convertValue 转 Map 失败，
            // 给出干净错误文本而非 Jackson 内部消息
            throw new McpToolException("tool call arguments must be a JSON object: " + argumentsJson, e, FailureKind.INVALID_ARGUMENT);
        }
        if (caller != null) {
            if (isClosed() || !tools.containsKey(name)) throw new McpToolException("unavailable replay tool");
            gate.start();
            checkCredential();
            return caller.apply(name, argumentsJson);
        }
        checkCredential();
        var ticket = gate.reserve(ProviderPricing.MCP);
        CallToolResult res;
        try {
            checkCredential();
            res = client.callTool(req);
        } catch (RuntimeException e) {
            StageGate.Revoked.rethrow(e);
            // SDK 层调用失败（超时、传输中断等）也统一转 McpToolException：message 作为 tool_result 回 LLM
            throw new McpToolException("tool " + name + " call failed", null, failureKind(e));
        }
        String text = res.content() == null ? "" : res.content().stream()
                .filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text())
                .collect(Collectors.joining("\n"));
        if (res.isError()) {
            throw new McpToolException("tool " + name + " failed: " + text);
        }
        ticket.settle(ProviderPricing.fixed(ProviderPricing.MCP));
        return text;
    }

    static FailureKind failureKind(RuntimeException failure) {
        StageGate.Revoked.rethrow(failure);
        Throwable cause = failure;
        FailureKind result = FailureKind.UNKNOWN;
        for (int i = 0; cause != null && i < 16; i++, cause = cause.getCause()) {
            if (cause instanceof com.autovoice.server.contracts.ContentSafetyPolicy.Blocked blocked) throw blocked;
            if (cause instanceof java.util.concurrent.CancellationException cancelled) throw cancelled;
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("MCP interrupted");
            }
            if (cause instanceof McpToolException typed) result = FailureKind.valueOf(typed.kind());
            else if (cause instanceof java.net.http.HttpTimeoutException
                    || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException) result = FailureKind.TRANSIENT;
        }
        return result;
    }

    private final java.util.concurrent.atomic.AtomicBoolean closed =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 会话是否已关闭(退役可观测;D11b 延迟退役验证用)。 */
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return; // 幂等:重复关闭不重复触碰客户端
        }
        try {
            if (client != null) client.close();
        } catch (RuntimeException ignored) {
            // 关闭失败不致命
        }
    }
}
