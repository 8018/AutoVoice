package com.autovoice.server.skillmcp;

/**
 * 平台返回的启用 skill 配置（GET /api/skills?enabled=true 的响应元素）。
 * toolsJson 为勾选清单 JSON 文本：[{"name":"...","enabled":true},...]。
 */
public record SkillConfig(String id, String name, String description, String scope, String mcpUrl,
                          String authHeader, String authValue, String toolsJson,
                          boolean enabled, long updatedAt, java.util.List<String> capabilities,
                          String releaseId) {

    public SkillConfig(String id, String name, String description, String scope, String mcpUrl,
                       String authHeader, String authValue, String toolsJson, boolean enabled,
                       long updatedAt, java.util.List<String> capabilities) {
        this(id, name, description, scope, mcpUrl, authHeader, authValue, toolsJson,
                enabled, updatedAt, capabilities, null);
    }

    public SkillConfig(String id, String name, String description, String scope, String mcpUrl,
                          String authHeader, String authValue, String toolsJson,
                          boolean enabled, long updatedAt) {
        this(id, name, description, scope, mcpUrl, authHeader, authValue, toolsJson, enabled, updatedAt, null);
    }

    public SkillConfig {
        if (capabilities != null) capabilities = java.util.List.copyOf(capabilities);
    }

    public SkillConfig(String id, String name, String description, String mcpUrl,
                       String authHeader, String authValue, String toolsJson,
                       boolean enabled, long updatedAt) {
        this(id, name, description, "llm", mcpUrl, authHeader, authValue, toolsJson, enabled, updatedAt);
    }

    /** Bind every connection field (including the credential reference) to the service-token projection. */
    public String fingerprint(String release) {
        try {
            return com.autovoice.server.contracts.skill.RuntimeManifest.sha256(JSON.writeValueAsString(
                    new SkillConfig(id, name, description, scope, mcpUrl, authHeader, authValue, toolsJson,
                            enabled, updatedAt, capabilities, release)));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("connection fingerprint failed", failure);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    public String normalizedScope() {
        return "chat".equals(scope) ? "chat" : "llm";
    }
}
