package com.autovoice.server.app;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.OnlineAudioSink;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TravelGuideServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SessionContext CONTEXT = new SessionContext("s-travel", "zh-CN", Map.of());

    @Test void waitsForBusinessAdmissionThenStreamsSearchGroundedMarkdown() throws Exception {
        try (MockWebServer search = new MockWebServer(); MockWebServer llm = new MockWebServer()) {
            search.start();
            llm.start();
            String page = JSON.writeValueAsString(Map.of(
                    "title", "故宫参观信息", "url", "https://example.org/gugong",
                    "passage", "故宫博物院适合安排半日参观"));
            search.enqueue(new MockResponse().setBody(JSON.writeValueAsString(
                    Map.of("Response", Map.of("Pages", List.of(page))))));
            llm.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"# 北京\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"两日游\\n- [故宫](https://example.org/gugong)\"}}]}\n\n"
                    + "data: [DONE]\n\n"));
            List<String> frames = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            OnlineAudioSink sink = new OnlineAudioSink() {
                @Override public void onDocument(String operation, String text) {
                    frames.add(operation + ":" + text);
                    if ("complete".equals(operation) || "error".equals(operation)) done.countDown();
                }
            };
            try (TravelGuideService service = new TravelGuideService(new OkHttpClient(), "", "AKIDdemo",
                    "demo-secret", "llm-key", search.url("/").toString(),
                    llm.url("/chat/completions").toString())) {
                long now = System.currentTimeMillis();
                var location = com.autovoice.server.contracts.RequestLocation.parse(Map.of("version", 1,
                        "latitude", 31.23, "longitude", 121.47, "coordinateSystem", "GCJ02",
                        "capturedAtEpochMs", now - 3_600_000, "ageMs", 3_600_000,
                        "accuracyMeters", 25, "source", "cached"), now).enriched(31.23, 121.47, "上海市");
                var planningContext = com.autovoice.server.contracts.RequestLocation.attach(CONTEXT, location);
                Reply marker = service.prepare(travelReply(), "北京两日游攻略", planningContext, "u-1", sink);
                assertEquals("travel", marker.intent().domain());
                assertEquals(0, search.getRequestCount(), "preparing a marker must not call search");
                service.admit(CONTEXT, "u-1");
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertEquals("start:", frames.get(0));
                assertEquals("delta:# 北京", frames.get(1));
                assertTrue(frames.get(2).contains("[故宫](https://example.org/gugong)"));
                assertEquals("complete:", frames.get(3));
                var searchRequest = search.takeRequest(1, TimeUnit.SECONDS);
                assertNotNull(searchRequest);
                assertEquals("SearchPro", searchRequest.getHeader("X-TC-Action"));
                assertEquals("2025-05-08", searchRequest.getHeader("X-TC-Version"));
                assertTrue(searchRequest.getHeader("Authorization").startsWith(
                        "TC3-HMAC-SHA256 Credential=AKIDdemo/"));
                assertTrue(searchRequest.getBody().readUtf8().contains("北京 2日游"));
                var llmBody = JSON.readTree(llm.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
                assertEquals("deepseek-flash", llmBody.path("model").asText());
                assertEquals("disabled", llmBody.path("thinking").path("type").asText());
                assertTrue(llmBody.toString().contains("https://example.org/gugong"));
                String system = llmBody.path("messages").get(0).path("content").asText();
                assertTrue(system.contains("上海市"));
                assertTrue(system.contains("cached"));
                assertTrue(system.contains("精度米=25.0"));
                assertTrue(system.contains("用户明确指定的城市或目的地优先"));
                assertTrue(llmBody.path("messages").get(1).path("content").asText().contains("城市：北京"));
            }
        }
    }

    @Test void cancelledMarkerNeverStartsProviderCalls() throws Exception {
        try (MockWebServer search = new MockWebServer(); MockWebServer llm = new MockWebServer()) {
            search.start();
            llm.start();
            try (TravelGuideService service = new TravelGuideService(new OkHttpClient(), "key", "llm",
                    search.url("/SearchPro").toString(), llm.url("/chat").toString())) {
                service.prepare(travelReply(), "北京有什么好玩的", CONTEXT, "u-2", OnlineAudioSink.NOOP);
                service.cancel(CONTEXT, "u-2");
                service.admit(CONTEXT, "u-2");
                assertEquals(0, search.getRequestCount());
            }
        }
    }

    @Test void malformedTravelMarkerDoesNotCreateTask() {
        Intent intent = Intent.of("1.0", "travel", "plan_guide", Map.of(
                "city", SlotValue.stringValue("北京")), 1, "llm.plan_travel", null);
        Reply malformed = Reply.ofAction(intent, "正在生成攻略");
        try (TravelGuideService service = new TravelGuideService(new OkHttpClient(), "key", "llm",
                "https://example.org/search", "https://example.org/chat")) {
            assertSame(malformed, service.prepare(malformed, "北京攻略", CONTEXT, "u-3", OnlineAudioSink.NOOP));
            service.admit(CONTEXT, "u-3");
        }
    }

    @Test void fallsBackToLlmWhenSearchCredentialsAreMissing() throws Exception {
        try (MockWebServer llm = new MockWebServer()) {
            llm.start();
            llm.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"# 北京两日游\"}}]}\n\n"
                    + "data: [DONE]\n\n"));
            List<String> frames = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            OnlineAudioSink sink = new OnlineAudioSink() {
                @Override public void onDocument(String operation, String text) {
                    frames.add(operation + ":" + text);
                    if ("complete".equals(operation) || "error".equals(operation)) done.countDown();
                }
            };
            try (TravelGuideService service = new TravelGuideService(new OkHttpClient(), "", "", "",
                    "llm-key", "https://api.wsa.cloud.tencent.com/SearchPro",
                    llm.url("/chat/completions").toString())) {
                service.prepare(travelReply(), "北京两日游攻略", CONTEXT, "u-fallback-1", sink);
                service.admit(CONTEXT, "u-fallback-1");
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertEquals(List.of("start:", "delta:# 北京两日游", "complete:"), frames);
                var llmBody = JSON.readTree(llm.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
                assertTrue(llmBody.path("messages").get(0).path("content").asText().contains("未接入实时联网搜索"));
            }
        }
    }

    @Test void fallsBackToLlmWhenSearchProReturnsError() throws Exception {
        try (MockWebServer search = new MockWebServer(); MockWebServer llm = new MockWebServer()) {
            search.start();
            llm.start();
            search.enqueue(new MockResponse().setBody(JSON.writeValueAsString(
                    Map.of("Response", Map.of("Error", Map.of("Code", "AuthFailure", "Message", "invalid key"))))));
            llm.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"# 北京经典路线\"}}]}\n\n"
                    + "data: [DONE]\n\n"));
            List<String> frames = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            OnlineAudioSink sink = new OnlineAudioSink() {
                @Override public void onDocument(String operation, String text) {
                    frames.add(operation + ":" + text);
                    if ("complete".equals(operation) || "error".equals(operation)) done.countDown();
                }
            };
            try (TravelGuideService service = new TravelGuideService(new OkHttpClient(), "", "AKIDdemo",
                    "bad-secret", "llm-key", search.url("/").toString(),
                    llm.url("/chat/completions").toString())) {
                service.prepare(travelReply(), "北京两日游攻略", CONTEXT, "u-fallback-2", sink);
                service.admit(CONTEXT, "u-fallback-2");
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertEquals(1, search.getRequestCount());
                assertEquals(List.of("start:", "delta:# 北京经典路线", "complete:"), frames);
            }
        }
    }

    private static Reply travelReply() {
        Intent intent = Intent.of("1.0", "travel", "plan_guide", Map.of(
                "city", SlotValue.stringValue("北京"), "days", SlotValue.number(2)),
                1, "llm.plan_travel", null);
        return Reply.ofAction(intent, "正在生成北京两日游攻略");
    }
}
