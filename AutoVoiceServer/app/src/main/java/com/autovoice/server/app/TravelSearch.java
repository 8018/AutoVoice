package com.autovoice.server.app;

import com.autovoice.server.app.TravelTasks.Task;
import com.autovoice.server.contracts.cost.CostLedger.*;
import com.autovoice.server.contracts.invite.ProviderPricing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** SearchPro request and bounded source extraction. The search ticket never funds the model. */
final class TravelSearch {
    private static final Logger LOG = LoggerFactory.getLogger(TravelSearch.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MediaType JSON_BODY = MediaType.get("application/json; charset=utf-8");
    static final Quote SEARCH = new Quote(Service.TRAVEL_SEARCH, 50_000_000L, 1);
    private static final int MAX_SOURCES = 8;

    private final Call.Factory client;
    private final Clock clock;
    private final String searchKey;
    private final String secretId;
    private final String secretKey;
    private final String searchEndpoint;

    TravelSearch(Call.Factory client, Clock clock, String searchKey, String secretId, String secretKey,
                 String searchEndpoint) {
        this.client = client;
        this.clock = clock;
        this.searchKey = searchKey == null ? "" : searchKey.strip();
        this.secretId = secretId == null ? "" : secretId.strip();
        this.secretKey = secretKey == null ? "" : secretKey.strip();
        this.searchEndpoint = searchEndpoint;
    }

    boolean configured() {
        return !searchKey.isBlank() || (!secretId.isBlank() && !secretKey.isBlank());
    }

    String fetchSourcesOrFallback(Task task) {
        if (!configured()) {
            LOG.info("SearchPro credentials not configured, falling back to LLM-only travel guide");
            return "";
        }
        try {
            String sources = search(task);
            if (sources.isBlank()) {
                LOG.warn("SearchPro returned no usable sources, falling back to LLM-only travel guide");
            }
            return sources;
        } catch (Exception error) {
            if (!task.active()) {
                return "";
            }
            LOG.warn("SearchPro failed, falling back to LLM-only travel guide");
            return "";
        }
    }

    private String search(Task task) throws IOException {
        var body = JSON.createObjectNode();
        body.put("Query", task.city + " " + task.days + "日游 景点 路线 攻略");
        String payload = JSON.writeValueAsString(body);
        Request.Builder builder;
        if (!secretId.isBlank() && !secretKey.isBlank()) {
            long timestamp = clock.instant().getEpochSecond();
            builder = new Request.Builder().url(searchEndpoint)
                    .header("Host", TencentCloudTc3Signer.host())
                    .header("Content-Type", TencentCloudTc3Signer.contentType())
                    .header("X-TC-Action", "SearchPro")
                    .header("X-TC-Version", "2025-05-08")
                    .header("X-TC-Timestamp", Long.toString(timestamp))
                    .header("Authorization", TencentCloudTc3Signer.authorization(
                            secretId, secretKey, payload, timestamp));
        } else {
            builder = new Request.Builder().url(searchEndpoint)
                    .header("Authorization", "Bearer " + searchKey);
        }
        Request request = builder.post(RequestBody.create(payload, JSON_BODY)).build();
        try (Response response = task.execute(client, request)) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("SearchPro HTTP " + response.code());
            }
            JsonNode root = JSON.readTree(response.body().byteStream());
            JsonNode tcError = root.path("Response").path("Error");
            if (!tcError.isMissingNode() && !tcError.isNull()) {
                throw new IOException("SearchPro error");
            }
            JsonNode pages = root.path("Response").path("Pages");
            if (!pages.isArray()) throw new IOException("SearchPro Pages missing");
            task.first.settle(ProviderPricing.fixed(SEARCH));
            StringBuilder sources = new StringBuilder();
            int index = 0;
            for (JsonNode item : pages) {
                if (index >= MAX_SOURCES) break;
                JsonNode page = item.isTextual() ? JSON.readTree(item.asText()) : item;
                String title = value(page, "Title", "title");
                String url = value(page, "Url", "url");
                String passage = value(page, "Passage", "passage", "Content", "content");
                if ((!url.startsWith("https://") && !url.startsWith("http://")) || passage.isBlank()) continue;
                sources.append('[').append(++index).append("] ").append(title, 0, Math.min(title.length(), 120))
                        .append("\nURL: ").append(url, 0, Math.min(url.length(), 500))
                        .append("\n摘要: ").append(passage, 0, Math.min(passage.length(), 900)).append("\n\n");
            }
            return sources.toString();
        }
    }

    private static String value(JsonNode node, String... names) {
        for (String name : names) if (node.path(name).isTextual()) return node.path(name).asText("");
        return "";
    }
}
