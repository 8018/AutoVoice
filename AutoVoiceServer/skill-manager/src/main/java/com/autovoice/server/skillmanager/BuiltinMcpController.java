package com.autovoice.server.skillmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/** Shared stateless Streamable HTTP transport for a single built-in MCP tool. */
abstract class BuiltinMcpController {
    protected static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_PROTOCOL_VERSION = "2025-11-25";

    protected abstract String serverName();
    protected abstract String toolName();
    protected abstract String description();
    protected abstract String schema();
    protected abstract ResponseEntity<String> call(JsonNode id, String sessionId, JsonNode args);
    protected boolean authorized(HttpServletRequest request) { return true; }

    /** SDK 探测 SSE 通道：无状态纯 JSON-RPC 端点返回 405，客户端自动走 POST 请求-响应模式。 */
    @GetMapping
    public ResponseEntity<Void> getSse() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    /** 会话关闭确认。 */
    @DeleteMapping
    public ResponseEntity<Void> deleteSession() {
        return ResponseEntity.ok().build();
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handlePost(@RequestBody(required = false) String body,
                                             HttpServletRequest request) {
        if (body == null || body.isBlank()) {
            return jsonResponse(HttpStatus.BAD_REQUEST, null,
                    rpcError(null, -32700, "empty request body"));
        }
        JsonNode req;
        try {
            req = MAPPER.readTree(body);
        } catch (Exception e) {
            return jsonResponse(HttpStatus.BAD_REQUEST, null,
                    rpcError(null, -32700, "invalid JSON: " + e.getMessage()));
        }
        String method = req.path("method").asText("");
        JsonNode id = req.get("id");
        String sessionId = request.getHeader("MCP-Session-Id");

        return switch (method) {
            case "initialize" -> handleInitialize(id, request);
            case "notifications/initialized" -> ResponseEntity.status(HttpStatus.ACCEPTED).build();
            case "ping" -> jsonResponse(HttpStatus.OK, sessionId, rpcResult(id, MAPPER.createObjectNode()));
            case "tools/list" -> handleListTools(id, sessionId);
            case "tools/call" -> authorized(request)
                    ? handleCallTool(id, sessionId, req.path("params"))
                    : ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            default -> jsonResponse(HttpStatus.OK, sessionId,
                    rpcError(id, -32601, "method not found: " + method));
        };
    }

    private ResponseEntity<String> handleInitialize(JsonNode id, HttpServletRequest request) {
        String protocol = request.getHeader("MCP-Protocol-Version");
        ObjectNode result = MAPPER.createObjectNode();
        result.put("protocolVersion",
                protocol == null || protocol.isBlank() ? DEFAULT_PROTOCOL_VERSION : protocol);
        result.putObject("capabilities").putObject("tools");
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", "autovoice-" + serverName() + "-mcp");
        serverInfo.put("version", "1.0.0");
        return jsonResponse(HttpStatus.OK, serverName() + "-session", rpcResult(id, result));
    }

    private ResponseEntity<String> handleListTools(JsonNode id, String sessionId) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        ObjectNode tool = tools.addObject();
        tool.put("name", toolName());
        tool.put("description", description());
        try {
            tool.set("inputSchema", MAPPER.readTree(schema()));
        } catch (Exception e) {
            throw new IllegalStateException("invalid builtin input schema", e);
        }
        return jsonResponse(HttpStatus.OK, sessionId, rpcResult(id, result));
    }

    private ResponseEntity<String> handleCallTool(JsonNode id, String sessionId, JsonNode params) {
        String name = params.path("name").asText("");
        if (!toolName().equals(name)) {
            return jsonResponse(HttpStatus.OK, sessionId,
                    rpcError(id, -32602, "unknown tool: " + name));
        }
        JsonNode args = params.path("arguments");
        return call(id, sessionId, args);
    }

    protected static ObjectNode toolError(String message) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", message);
        result.put("isError", true);
        return result;
    }

    protected static ObjectNode rpcResult(JsonNode id, ObjectNode result) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("jsonrpc", "2.0");
        if (id != null) {
            out.set("id", id);
        }
        out.set("result", result);
        return out;
    }

    protected static ObjectNode rpcError(JsonNode id, int code, String message) {
        ObjectNode err = MAPPER.createObjectNode();
        err.put("code", code);
        err.put("message", message);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("jsonrpc", "2.0");
        if (id != null) {
            out.set("id", id);
        } else {
            out.putNull("id");
        }
        out.set("error", err);
        return out;
    }

    protected static ResponseEntity<String> jsonResponse(HttpStatus status, String sessionId, ObjectNode body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (sessionId != null && !sessionId.isBlank()) {
            headers.set("MCP-Session-Id", sessionId);
        }
        return new ResponseEntity<>(body.toString(), headers, status);
    }
}
