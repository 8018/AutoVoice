package com.autovoice.server.skillmanager;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** 平台侧工具发现：连接一次 MCP server，list_tools 返回工具清单（不落库）。 */
public final class McpDiscoveryClient {

    private final long connectTimeoutMs;

    public McpDiscoveryClient(long connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public List<ToolInfo> discover(String mcpUrl, String authHeader, String authValue) throws IOException {
        return withClient(mcpUrl,authHeader,authValue,c->{
            ListToolsResult listed = c.listTools();
            List<ToolInfo> out = new ArrayList<>();
            for (Tool t : listed.tools()) {
                out.add(new ToolInfo(t.name(), t.description() == null ? "" : t.description(),
                        t.inputSchema() == null ? java.util.Map.of("type", "object") : t.inputSchema()));
            }
            return out;
        });
    }

    record ReadResult(String content,boolean error) {}
    ReadResult read(SkillRecord source,String name,com.fasterxml.jackson.databind.JsonNode args) throws IOException {
        URI uri=URI.create(source.mcpUrl());
        boolean search=name.equals("web_search") && source.id().equals("builtin-web-search")
                && source.mcpUrl().equals("http://127.0.0.1:8093/mcp/web-search");
        boolean date=name.equals("get_current_datetime") && source.id().equals("builtin-datetime")
                && source.mcpUrl().equals("http://127.0.0.1:8093/mcp/datetime");
        boolean weather=name.equals("maps_weather") && source.id().equals("amap-maps")
                && "https".equals(uri.getScheme()) && "mcp.amap.com".equals(uri.getRawAuthority()) && "/mcp".equals(uri.getRawPath());
        boolean permitted=false;
        for(var tool:StudioStore.JSON.readTree(source.toolsJson())){
            if(name.equals(tool.path("name").asText()) && tool.path("enabled").asBoolean()
                    && tool.path("readOnly").asBoolean()) permitted=true;
        }
        if(!source.enabled() || !"llm".equals(source.scope()) || !permitted || !(date||weather||search) || !args.isObject())
            throw new IOException("not approved");
        return withClient(source.mcpUrl(),search?WebSearchMcpController.HEADER:"",
                search?System.getenv("SKILL_SERVICE_TOKEN"):"",client->{
            var response=client.callTool(new McpSchema.CallToolRequest(name,StudioStore.JSON.convertValue(args,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String,Object>>(){})));
            String text=response.content().stream().filter(McpSchema.TextContent.class::isInstance)
                    .map(v->((McpSchema.TextContent)v).text()).collect(java.util.stream.Collectors.joining("\n"));
            if(text.length()>64000) throw new IllegalArgumentException("response too large");
            return new ReadResult(text,Boolean.TRUE.equals(response.isError()));
        });
    }

    private <T> T withClient(String mcpUrl,String authHeader,String authValue,
                             java.util.function.Function<McpSyncClient,T> action) throws IOException {
        // SDK 2.0.0 实测签名（同 skill-mcp 的 McpToolSession）：builder 只收 String（无 URI 重载）；
        // httpRequestCustomizer 是 5 参 lambda（多一个 McpTransportContext）
        HttpClientStreamableHttpTransport.Builder tb = HttpClientStreamableHttpTransport
                .builder(mcpUrl)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs));
        // SDK 2.0.0：所有请求走 resolveUri(base, "/mcp")，Java URI.resolve 会丢弃 base 的
        // query 与自定义子路径（如高德 ?key= 或内置 /mcp/datetime）。
        // 修复：存在 query 或非根路径时将 endpoint 设为完整 URL，确保路径与 query 均保留。
        URI mcpUri = URI.create(mcpUrl);
        boolean hasCustomPath = mcpUri.getRawPath() != null
                && !mcpUri.getRawPath().isEmpty() && !"/".equals(mcpUri.getRawPath());
        if (mcpUri.getRawQuery() != null || hasCustomPath) {
            tb.endpoint(mcpUrl);
        }
        if (authHeader != null && !authHeader.isBlank()) {
            String header = authHeader;
            String value = authValue == null ? "" : authValue;
            tb.httpRequestCustomizer((HttpRequest.Builder b, String method, URI endpoint,
                                      String body, McpTransportContext ctx) -> b.header(header, value));
        }
        McpSyncClient c = null;
        try {
            // transport 构建 + initialize + list_tools 统一在 try 内：SDK 失败抛 RuntimeException，
            // 全部转 IOException（方法契约），并确保关闭客户端
            c = McpClient.sync(tb.build())
                    .requestTimeout(Duration.ofMillis(connectTimeoutMs))
                    .clientInfo(McpSchema.Implementation.builder("autovoice-skill-manager", "1.0").build())
                    .build();
            c.initialize();
            return action.apply(c);

        } catch (RuntimeException e) {
            throw new IOException("mcp discover failed: " + e.getMessage(), e);
        } finally {
            if (c != null) {
                try {
                    c.closeGracefully();
                } catch (RuntimeException ignored) {
                    // 关闭失败不覆盖原始异常
                }
            }
        }
    }
}
