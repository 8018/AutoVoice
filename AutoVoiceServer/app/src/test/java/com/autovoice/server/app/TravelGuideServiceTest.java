package com.autovoice.server.app;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.cost.CostLedger.*;
import com.autovoice.server.llm.DeepSeekPricing;
import com.autovoice.server.businesscatalog.speech.OperationSink;
import java.util.concurrent.atomic.AtomicInteger;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;
import com.autovoice.server.contracts.dialogue.Reply;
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

    @Test void invalidDaysDoNotReserveTasks() {
        try (var service = new TravelGuideService(new OkHttpClient(), "key", "llm",
                "https://example.org/search", "https://example.org/chat")) {
            for (var days : List.of(SlotValue.number(1.5), SlotValue.number(3.1), SlotValue.number(0),
                    SlotValue.number(4), SlotValue.stringValue("2"), new SlotValue("string", 2, null),
                    new SlotValue("number", 4294967297L, null))) {
                var intent = Intent.of("1.0", "travel", "plan_guide", Map.of(
                        "city", SlotValue.stringValue("北京"), "days", days), 1, "llm.plan_travel", null);
                service.prepare(Reply.ofAction(intent, "攻略"), "北京攻略", CONTEXT, "u", OnlineAudioSink.NOOP);
                assertEquals(0, service.activeTasks(), days.toString());
                assertEquals(0, service.pendingExpirations());
            }
        }
    }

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
                var location = com.autovoice.server.businesscatalog.context.RequestLocation.parse(Map.of("version", 1,
                        "latitude", 31.23, "longitude", 121.47, "coordinateSystem", "GCJ02",
                        "capturedAtEpochMs", now - 3_600_000, "ageMs", 3_600_000,
                        "accuracyMeters", 25, "source", "cached"), now).enriched(31.23, 121.47, "上海市");
                var planningContext = com.autovoice.server.businesscatalog.context.RequestLocation.attach(CONTEXT, location);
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
                assertFalse(llmBody.has("stream_options"));
                assertFalse(llmBody.has("max_tokens"));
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

    @Test void safetyFilteredGuideDoesNotPublishBufferedTextAsSuccess() throws Exception {
        try (var llm = new MockWebServer()) {
            llm.enqueue(new MockResponse().setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"部分内容\"}}]}\n\n"
                    + "data: {\"choices\":[{\"finish_reason\":\"content_filter\",\"delta\":{}}]}\n\n"
                    + "data: [DONE]\n\n"));
            var terminal = new java.util.concurrent.CompletableFuture<String>();
            var sink = new OnlineAudioSink() {
                public void onDocument(String op, String text) {
                    if ("complete".equals(op) || "error".equals(op)) terminal.complete(op + ":" + text);
                }
            };
            try (var service = new TravelGuideService(new OkHttpClient(), "", "llm",
                    llm.url("/unused").toString(), llm.url("/").toString())) {
                service.prepare(travelReply(), "北京一日游", CONTEXT, "ut", sink);
                service.admit(CONTEXT, "ut");
                assertEquals("error:不支持这个问题，换个别的吧。", terminal.get(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test void safetyBlockedSourcesNeverReachGeneration() throws Exception {
        try (var search = new MockWebServer(); var llm = new MockWebServer()) {
            var page = Map.of("title", "test", "url", "https://example.org", "passage", "政治新闻");
            search.enqueue(new MockResponse().setBody(JSON.writeValueAsString(
                    Map.of("Response", Map.of("Pages", List.of(page))))));
            llm.enqueue(new MockResponse().setBody("data: [DONE]\n\n"));
            var events = new CopyOnWriteArrayList<String>();
            var done = new CountDownLatch(1);
            var sink = new OnlineAudioSink() {
                public void onDocument(String op, String text) {
                    events.add(op + ":" + text);
                    if ("complete".equals(op) || "error".equals(op)) done.countDown();
                }
            };
            try (var service = new TravelGuideService(new OkHttpClient(), "key", "llm",
                    search.url("/").toString(), llm.url("/").toString())) {
                service.prepare(travelReply(), "北京一日游", CONTEXT, "ut", sink);
                service.admit(CONTEXT, "ut");
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertEquals(List.of("start:", "error:不支持这个问题，换个别的吧。"), events);
                assertEquals(1, search.getRequestCount());
                assertEquals(0, llm.getRequestCount());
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
            assertEquals(0, service.activeTasks());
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

    static final class Document implements OperationSink, OperationSink.Authority {
        Travel guide;
        final List<String> frames = new CopyOnWriteArrayList<>();
        public Authority cancellationRegistrar() { return this; }
        public boolean active() { return true; }
        public boolean tryStart() { return false; } // Model deadline elapsed.
        public boolean commit(Runnable change) { change.run(); return true; }
        public void accept(Runnable action) { throw new AssertionError(); }
        public boolean prepareTravel(Travel operation, Runnable register) {
            guide = operation;
            register.run();
            return true;
        }
        public void onDocument(String operation, String text) { frames.add(operation); }
    }

    @Test void searchThenGenerationRequiresAnotherGrantAndCannotReplay503() throws Exception {
        for (boolean allowed : List.of(false, true)) {
            try (var search = new MockWebServer(); var llm = new MockWebServer()) {
                var retry = new MockResponse().setResponseCode(503).setHeader("Retry-After", "0");
                search.enqueue(retry);
                search.enqueue(new MockResponse().setResponseCode(500));
                llm.enqueue(retry);
                llm.enqueue(new MockResponse().setResponseCode(500));
                try (var service = new TravelGuideService(new OkHttpClient(), "search", "model",
                        search.url("/").toString(), llm.url("/").toString())) {
                    var out = new Document();
                    service.prepare(travelReply(), "plan", CONTEXT, "u", out);
                    assertEquals(1, service.pendingExpirations());
                    var grants = new AtomicInteger();
                    out.guide.admit(() -> { grants.incrementAndGet(); return allowed; })
                            .toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertEquals(1, grants.get());
                    assertEquals(1, search.getRequestCount());
                    assertEquals(allowed ? 1 : 0, llm.getRequestCount());
                    assertEquals(List.of("start", "error"), out.frames);
                    assertEquals(0, service.pendingExpirations());
                    assertEquals(0, service.activeTasks());
                }
            }
        }
    }

    @Test void prepaidGenerationAndRevocationCleanExactTask() throws Exception {
        try (var llm = new MockWebServer()) {
            llm.enqueue(new MockResponse().setBody("data: [DONE]\n\n"));
            try (var service = new TravelGuideService(new OkHttpClient(), "", "model",
                    "", llm.url("/").toString())) {
                var old = new Document();
                var current = new Document();
                service.prepare(travelReply(), "plan", CONTEXT, "u", old);
                service.prepare(travelReply(), "plan", CONTEXT, "u", current);
                old.guide.cancel();
                old.guide.cancel();
                assertEquals(1, service.pendingExpirations());
                assertEquals(1, service.activeTasks());
                current.guide.admit(() -> { throw new AssertionError(); }).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(1, llm.getRequestCount());
                assertEquals(List.of("start", "complete"), current.frames);
                assertEquals(0, service.pendingExpirations());
                assertEquals(0, service.activeTasks());
            }
        }
    }

    @Test void separatesSearchAndGenerationTicketsWithUsageOnlyChunk() throws Exception {
        for (boolean search : List.of(true, false)) {
            try (var server = new MockWebServer()) {
                if (search) server.enqueue(new MockResponse().setBody("""
                        {"Response":{"Pages":[]}}
                        """));
                server.enqueue(new MockResponse().setBody("""
                        data: {"choices":[{"delta":{"content":"guide"}}]}
                        data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_cache_hit_tokens":2}}
                        data: [DONE]
                        """));
                try (var service = new TravelGuideService(new OkHttpClient(), search ? "key" : "", "model",
                        server.url("/search").toString(), server.url("/generate").toString())) {
                    var out = new Document();
                    service.prepare(travelReply(), "plan", CONTEXT, "u", out);
                    var quotes = new CopyOnWriteArrayList<com.autovoice.server.contracts.AttemptTicket.Reservation>();
                    var amounts = new CopyOnWriteArrayList<Amount>();
                    quotes.add(out.guide.firstQuote());
                    out.guide.admit(amount -> amounts.add((Amount) amount), quote -> {
                        quotes.add(quote);
                        return amount -> amounts.add((Amount) amount);
                    }).toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertEquals(List.of("start", "delta", "complete"), out.frames);
                    assertEquals(search ? 2 : 1, quotes.size());
                    assertEquals(quotes.size(), amounts.size());
                    if (search) {
                        assertEquals("/search", server.takeRequest().getPath());
                        assertEquals(new Quote(Service.TRAVEL_SEARCH, 50_000_000, 1), quotes.getFirst());
                        assertEquals(50_000_000, amounts.getFirst().nanos());
                    }
                    var bytes = server.takeRequest().getBody().readByteArray();
                    assertEquals(ProviderPricing.deepSeekFor(Service.TRAVEL, search ? bytes.length : 256 * 1024),
                            quotes.getLast());
                    assertEquals(2048, JSON.readTree(bytes).path("max_tokens").asInt());
                    assertTrue(JSON.readTree(bytes).path("stream_options").path("include_usage").asBoolean());
                    assertEquals(new Amount(56_080, 10, 5, 0, 0, 0, 1, 2), amounts.getLast());
                }
            }
        }
    }

    @Test void duplicateTravelCountersNeverReleaseTheReservation() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("""
                    data: {"choices":[{"delta":{"content":"guide"}}]}
                    data: {"choices":[],"usage":{"prompt_tokens":500,"prompt_tokens":1,"completion_tokens":2}}
                    data: [DONE]
                    """));
            try (var service = new TravelGuideService(new OkHttpClient(), "", "model",
                    server.url("/search").toString(), server.url("/generate").toString())) {
                var out = new Document();
                service.prepare(travelReply(), "plan", CONTEXT, "u", out);
                var amounts = new CopyOnWriteArrayList<Amount>();
                out.guide.admit(amount -> amounts.add((Amount) amount), quote -> fail())
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(List.of("start", "delta", "error"), out.frames);
                assertTrue(amounts.isEmpty());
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
