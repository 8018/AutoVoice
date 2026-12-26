package com.autovoice.server.skillmcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * skill 平台拉取客户端：GET {baseUrl}/api/skills?enabled=true，带 X-Skill-Service-Token。
 * baseUrl 空白 → 功能关闭（fetchEnabled 返回空表，isEnabled false）。
 */
public class SkillPlatformClient {

    public static final String SERVICE_TOKEN_HEADER = "X-Skill-Service-Token";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CALL_TIMEOUT_MS = 5_000;

    private final OkHttpClient client;
    private final String baseUrl;
    private final Path checkpoint;
    private final String serviceToken;

    public SkillPlatformClient(String baseUrl, String serviceToken) {
        this(DefaultClient.INSTANCE, baseUrl, serviceToken);
    }

    public SkillPlatformClient(String baseUrl, String serviceToken, Path checkpoint) {
        this(DefaultClient.INSTANCE, baseUrl, serviceToken, checkpoint);
    }

    private static final class DefaultClient {
        static final OkHttpClient INSTANCE = new OkHttpClient();
    }

    SkillPlatformClient(OkHttpClient client, String baseUrl, String serviceToken) {
        this(client, baseUrl, serviceToken, Path.of(System.getenv().getOrDefault("SKILL_GATEWAY_CHECKPOINT",
                "gateway-state/skill-checkpoint.json")));
    }

    private SkillPlatformClient(OkHttpClient client, String baseUrl, String serviceToken, Path checkpoint) {
        this.checkpoint = java.util.Objects.requireNonNull(checkpoint);
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false)
                .callTimeout(CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS).build();
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        this.serviceToken = serviceToken;
    }

    Path checkpoint() { return checkpoint; }

    public Map<String, Long> fetchRevocations() throws IOException {
        if (serviceToken == null || serviceToken.isBlank()) throw new IOException("missing service token");
        var request = new Request.Builder().url(baseUrl + "/api/skills/revocations")
                .header(SERVICE_TOKEN_HEADER, serviceToken).cacheControl(okhttp3.CacheControl.FORCE_NETWORK).build();
        try (var response = client.newCall(request).execute()) {
            if (response.code() != 200 || response.body() == null)
                throw new IOException("revocations HTTP " + response.code());
            return GatewayCheckpoint.watermarks(response.body().bytes());
        }
    }

    public boolean isEnabled() {
        return !baseUrl.isEmpty();
    }

    /** 拉取全部启用 skill；HTTP 非 2xx 或解析失败抛 IOException（调用方保留旧快照）。 */
    public List<SkillConfig> fetchEnabled() throws IOException {
        if (!isEnabled()) {
            return List.of();
        }
        Request req = new Request.Builder()
                .url(baseUrl + "/api/skills?enabled=true")
                .header(SERVICE_TOKEN_HEADER, serviceToken)
                .build();
        try (Response resp = client.newCall(req).execute()) {
            String body = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                throw new IOException("skill platform pull failed: HTTP " + resp.code());
            }
            return MAPPER.readValue(body, new TypeReference<List<SkillConfig>>() {});
        }
    }

    /**
     * 拉取平台级 system prompt（GET /api/config/system-prompt）。
     * 不可用（未接入 / 非 2xx / 解析失败）返回 null —— 调用方保留现值，不抛。
     */
    public String fetchSystemPrompt() {
        return fetchPrompt("/api/config/system-prompt");
    }

    /** 拉取 S2S 闲聊域独立 system prompt；失败返回 null 并保留旧快照。 */
    public String fetchChatSystemPrompt() {
        return fetchPrompt("/api/config/chat-system-prompt");
    }

    /**
     * Fetch the active platform release projection (skills, ranges, grants, declared tools).
     * A configured platform must supply a valid managed projection, including on cold start.
     */
    public PlatformConfig fetchPlatformConfig() {
        if (!isEnabled()) return null;
        if (serviceToken == null || serviceToken.isBlank()) throw new IllegalStateException("missing service token");
        try {
            Request req = new Request.Builder()
                    .url(baseUrl + "/api/skills/platform-config")
                    .header(SERVICE_TOKEN_HEADER, serviceToken)
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) throw new IOException("platform HTTP " + resp.code());
                PlatformConfig config = MAPPER.readValue(resp.body().byteStream(), PlatformConfig.class);
                // Evaluation snapshots do not use HTTP and have no persisted release lineage.
                if (config == null || !config.managed() || config.releaseId().isBlank()
                        || (config.releaseSeq() == 0 && !"initial".equals(config.releaseId()))
                        || (config.releaseSeq() > 1 && config.parentReleaseId().isBlank())
                        || !config.acceptedFromHashes().contains(config.contentHash()))
                    throw new IOException("incomplete release projection");
                return config;
            }
        } catch (IOException e) {
            throw new IllegalStateException("runtime projection unavailable", e);
        }
    }

    private String fetchPrompt(String path) {
        if (!isEnabled()) {
            return null;
        }
        try {
            Request req = new Request.Builder()
                    .url(baseUrl + path)
                    .header(SERVICE_TOKEN_HEADER, serviceToken)
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    return null;
                }
                String body = resp.body() == null ? "" : resp.body().string();
                return MAPPER.readTree(body).path("value").asText(null);
            }
        } catch (Exception e) {
            return null;
        }
    }
}
