package com.autovoice.server.skillmanager;

/** API 响应体。authValue 按视图掩码（管理端 "****" / 网关明文）。 */
public record SkillResponse(String id, String name, String description, String scope, String mcpUrl,
                            String authHeader, String authValue, String toolsJson,
                            boolean enabled, long updatedAt, java.util.List<String> capabilities,
                          String releaseId) {

    public SkillResponse(String id, String name, String description, String scope, String mcpUrl,
                       String authHeader, String authValue, String toolsJson, boolean enabled,
                       long updatedAt, java.util.List<String> capabilities) {
        this(id, name, description, scope, mcpUrl, authHeader, authValue, toolsJson,
                enabled, updatedAt, capabilities, null);
    }

    public SkillResponse(String id, String name, String description, String scope, String mcpUrl,
                            String authHeader, String authValue, String toolsJson,
                            boolean enabled, long updatedAt) {
        this(id, name, description, scope, mcpUrl, authHeader, authValue, toolsJson, enabled, updatedAt, null);
    }

    public SkillResponse {
        if (capabilities != null) capabilities = java.util.List.copyOf(capabilities);
    }

    public SkillResponse(String id, String name, String description, String mcpUrl,
                         String authHeader, String authValue, String toolsJson,
                         boolean enabled, long updatedAt) {
        this(id, name, description, "llm", mcpUrl, authHeader, authValue, toolsJson, enabled, updatedAt);
    }
}
