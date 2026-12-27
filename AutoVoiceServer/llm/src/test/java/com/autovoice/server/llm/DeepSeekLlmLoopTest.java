package com.autovoice.server.llm;

import com.autovoice.server.contracts.invite.ProviderPricing;
import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.invite.InviteRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class DeepSeekLlmLoopTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void safetyStopsBeforeDispatchOrBeforeNextModelRound(boolean badArgument) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            var body = MAPPER.createObjectNode();
            var calls = body.putArray("choices").addObject().putObject("message").putArray("tool_calls");
            for (String query : badArgument ? List.of("北京", "\\u653f\\u6cbb") : List.of("北京")) {
                calls.addObject().put("id", "c" + calls.size()).put("type", "function").putObject("function")
                        .put("name", "poi_search").put("arguments", "{\"query\":\"" + query + "\"}");
            }
            server.enqueue(new MockResponse().setBody(body.toString()));
            server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"不应重试\"}}]}"));
            var executed = new AtomicInteger();
            ToolProvider tools = () -> List.of(new FunctionTool("poi_search", "查找", "{\"type\":\"object\"}",
                    com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY));
            try (var provider = new DeepSeekLlmProvider(new TestModelTransport(new OkHttpClient()), "test", server.url("/").toString(),
                    NoopTelemetryRecorder.INSTANCE, tools, 5000, (name, args) -> {
                        executed.incrementAndGet();
                        return "种族歧视";
                    }, null)) {
                var answer = provider.chat("查找北京", new SessionContext("s", "zh", java.util.Map.of())).get(5, TimeUnit.SECONDS);
                assertEquals("不支持这个问题，换个别的吧。", answer.text());
                assertEquals(badArgument ? 0 : 1, executed.get());
                assertEquals(1, server.getRequestCount());
            }
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void searchedNewsWaitsForAdmissionAndStreamsOnlyVisibleWords(boolean metered) throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("""
                    {"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"a","type":"function","function":{"name":"web_search","arguments":"{\\\"mode\\\":\\\"news\\\"}"}}]}}]}
                    """));
            server.enqueue(new MockResponse().setBody("""
                    data: {"choices":[{"delta":{"reasoning_content":"hidden"}}]}

                    data: {"choices":[{"delta":{"content":"今日"}}]}

                    data: {"choices":[{"delta":{"content":"新闻"}}]}

                    data: {"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2}}

                    data: [DONE]

                    """));
            var tasks = new ArrayList<com.autovoice.server.businesscatalog.NewsSlot.Generation>();
            com.autovoice.server.businesscatalog.NewsSlot slot = (task, cancel) -> tasks.add(task);
            ToolProvider tools = () -> List.of(new FunctionTool("web_search","新闻","{\"type\":\"object\"}",
                    com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY));
            var searches = new AtomicInteger();
            ToolExecutor executor = (name, args) -> {
                searches.incrementAndGet();
                return """
                        {"mode":"news","results":[{"title":"天气","source":"测试","date":"2026-12-15T11:00:00+08:00","url":"https://example.org"}]}
                        """;
            };
            try (var model = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()),"test",
                    server.url("/chat/completions").toString(),NoopTelemetryRecorder.INSTANCE,tools,5000,executor,null)) {
                var ctx = new SessionContext("s","zh",java.util.Map.of("news_stream_v1",slot,"markdown_reply",true));
                com.autovoice.server.contracts.StageGate gate = metered
                        ? () -> true : com.autovoice.server.contracts.StageGate.OPEN;
                var reply = model.chat("今日新闻",ctx,"u",gate).get(8,TimeUnit.SECONDS);
                assertEquals("news", reply.intent().domain());
                assertEquals("read_briefing", reply.intent().intent());
                assertEquals("llm.news", reply.intent().source());
                assertTrue(reply.intent().slots().isEmpty());
                assertEquals("正在整理新闻", reply.speakText());
                assertEquals("u", reply.candidate().turnId());
                assertEquals(1, tasks.size());
                assertEquals(1, server.getRequestCount());
                var out = new ArrayList<String>();
                var amounts = new ArrayList<com.autovoice.server.contracts.cost.CostLedger.Amount>();
                if (metered) tasks.getFirst().run(out::add, receipt -> amounts.add((com.autovoice.server.contracts.cost.CostLedger.Amount) receipt));
                else tasks.getFirst().run(out::add);
                assertEquals(List.of("今日","新闻"),out);
                assertEquals(1,searches.get());
                server.takeRequest();
                var bytes = server.takeRequest().getBody().readByteArray();
                var request = MAPPER.readTree(bytes);
                assertTrue(request.at("/messages/0/content").asText().contains("新闻以二级标题点明范围"));
                assertEquals("assistant", request.at("/messages/2/role").asText());
                assertEquals("a", request.at("/messages/3/tool_call_id").asText());
                assertEquals(metered, request.has("max_tokens"));
                assertEquals(metered, request.at("/stream_options/include_usage").asBoolean());
                if (metered) {
                    assertEquals(ProviderPricing.deepSeekFor(com.autovoice.server.contracts.cost.CostLedger.Service.NEWS,
                            bytes.length), tasks.getFirst().quote());
                    assertEquals(1, amounts.size());
                    assertEquals(22_000, amounts.getFirst().nanos());
                }
                assertTrue(request.path("stream").asBoolean());
                assertFalse(request.has("tools"));
            }
        }
    }


    static final ObjectMapper MAPPER = new ObjectMapper();

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"destinations\":[\"博物馆\"],\"location\":\"1,1\"}",
            "{\"destinations\":[\"武汉博物馆\"],\"city\":\"武汉\",\"location\":\"1,1\"}"})
    void cachedCityIsBoundEvenWhenModelOmitsOrInventsCity(String modelArguments) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            var body = MAPPER.createObjectNode();
            body.putArray("choices").addObject().putObject("message").putArray("tool_calls")
                    .addObject().put("id", "cached-city").put("type", "function").putObject("function")
                    .put("name", "resolve_navigation")
                    .put("arguments", modelArguments);
            server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString()));
            long now = System.currentTimeMillis();
            var location = com.autovoice.server.businesscatalog.context.RequestLocation.parse(java.util.Map.of("version", 1,
                    "latitude", 31.23, "longitude", 121.47, "coordinateSystem", "GCJ02",
                    "capturedAtEpochMs", now - 180_000, "ageMs", 180_000,
                    "accuracyMeters", 25, "source", "cached"), now).enriched(31.23, 121.47, "上海市");
            ToolProvider tools = () -> List.of(new FunctionTool("resolve_navigation", "导航", "{\"type\":\"object\"}",
                    com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY));
            var id = new DeviceIdentity("member", "device", 1, "test");
            var events = new java.util.concurrent.CopyOnWriteArrayList<TelemetryEvent>();
            StageGate gate = new StageGate() {
                public boolean tryStart() { return true; }
                public TelemetryRecorder scopeRecorder(TelemetryRecorder downstream) {
                    return InviteRecorder.bind(downstream, id);
                }
            };
            try (var provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test-key", server.url("/chat").toString(),
                    InviteRecorder.requireIdentity((key, event) -> events.add(event)), tools, 5_000, (name, args) -> {
                        try {
                            var bound = MAPPER.readTree(args);
                            assertFalse(bound.has("location"));
                            assertEquals("博物馆", bound.path("destinations").get(0).asText());
                            assertFalse(bound.has("city"), "reference must remain lower priority than explicit destination city");
                            assertEquals("上海市", bound.path("locationReferenceCity").asText());
                        } catch (java.io.IOException error) { throw new AssertionError(error); }
                        return "{\"destinations\":[{\"query\":\"博物馆\",\"candidates\":[{\"poiname\":\"上海博物馆\","
                                + "\"lat\":31.228,\"lon\":121.475}]}]}";
                    }, null)) {
                var context = com.autovoice.server.businesscatalog.context.RequestLocation.attach(new SessionContext("s", "zh", java.util.Map.of()), location);
                Reply reply = provider.chat("找博物馆", context, "same", gate).get(5, TimeUnit.SECONDS);
                assertTrue(events.stream().anyMatch(e -> "navigation_arguments".equals(e.stage())));
                assertTrue(events.stream().anyMatch(e -> "tool".equals(e.payload().get("phase"))));
                assertTrue(events.stream().allMatch(e -> id.telemetryId("same").equals(e.recordId())));
                assertNull(reply.intent());
                assertEquals("text",reply.kind());
                assertEquals(1, server.getRequestCount());
            }
        }
    }

    @Test
    void navigationCannotBypassResolutionAndUsesDeviceCoordinates() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (String name : List.of("navigate", "resolve_navigation")) {
                var body = MAPPER.createObjectNode();
                var fn = body.putArray("choices").addObject().putObject("message")
                        .putArray("tool_calls").addObject().put("id", name)
                        .put("type", "function").putObject("function");
                fn.put("name", name).put("arguments", name.equals("navigate")
                        ? "{\"poiname\":\"北京站\",\"lat\":39.9,\"lon\":116.4}"
                        : "{\"destinations\":[\"火车站\"],\"location\":\"116.4,39.9\"}");
                server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                        .setBody(body.toString()));
            }
            List<String> executed = new ArrayList<>();
            ToolProvider tools = () -> List.of(new FunctionTool("resolve_navigation", "导航", "{\"type\":\"object\"}",
                        com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY),
                        new com.autovoice.server.contracts.tools.FunctionTool("navigate", "导航动作", "{\"type\":\"object\"}",
                                com.autovoice.server.contracts.tools.ToolExecutionTraits.APPROVED_COMMIT));
            try (var provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test-key",
                    server.url("/chat").toString(), NoopTelemetryRecorder.INSTANCE,
                    tools, 5_000, (name, args) -> {
                        executed.add(name);
                        assertTrue(args.contains("104.06,30.65"));
                        assertFalse(args.contains("116.4,39.9"));
                        return "{\"destinations\":[{\"query\":\"火车站\",\"candidates\":[]}]}";
                    }, null)) {
                Reply result = provider.chat("导航到火车站", new SessionContext("s", "zh",
                        java.util.Map.of("latitude", 30.65, "longitude", 104.06))).get(10, TimeUnit.SECONDS);
                assertEquals(List.of("resolve_navigation"), executed);
                assertEquals("text", result.kind());
                assertNull(result.intent());
                assertEquals(2, server.getRequestCount(), "empty candidates must terminate the model loop");
            }
        }
    }

    /** 模拟 LLM：第 1 次请求 → 调 poi_search 工具；第 2 次 → 最终文本。记录收到的请求数与 body。 */
    private static MockWebServer twoRoundLlm(AtomicInteger calls, List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                int n = calls.incrementAndGet();
                try {
                    String bodyText = request.getBody().readUtf8();
                    bodies.add(bodyText);
                    JsonNode body = MAPPER.readTree(bodyText);
                    boolean hasTools = body.path("tools").isArray() && !body.path("tools").isEmpty();
                    String content;
                    if (n == 1 && hasTools) {
                        content = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,"
                                + "\"tool_calls\":[{\"id\":\"call-1\",\"type\":\"function\","
                                + "\"function\":{\"name\":\"poi_search\",\"arguments\":\"{\\\"query\\\":\\\"西湖\\\"}\"}}]}}]}";
                    } else {
                        content = "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"已为您查询到西湖附近的景点。\"}}]}";
                    }
                    return new MockResponse().setHeader("Content-Type", "application/json")
                            .setBody(content);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        });
        server.start();
        return server;
    }

    @Test
    void twoRoundToolLoop() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger execs = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        try (MockWebServer llm = twoRoundLlm(calls, bodies)) {
            ToolProvider tools = () -> List.of(new FunctionTool("poi_search", "搜索兴趣点",
                    "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}},\"required\":[\"query\"]}",
                    com.autovoice.server.contracts.tools.ToolExecutionTraits.INDEPENDENT_QUERY));
            ToolExecutor exec = (name, args) -> {
                execs.incrementAndGet();
                assertEquals("{\"query\":\"西湖\"}", args);
                return "西湖，国家 5A 级景区";
            };
            DeepSeekLlmProvider provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test-key",
                    llm.url("/chat/completions").toString(), NoopTelemetryRecorder.INSTANCE,
                    tools, 5_000, exec, null);
            Reply r = provider.chat("导航去西湖", new SessionContext("s1", "zh", java.util.Map.of()))
                    .get(10, TimeUnit.SECONDS);
            assertEquals("text", r.kind());
            assertEquals("已为您查询到西湖附近的景点。", r.text());
            assertEquals(2, calls.get());
            assertEquals(1, execs.get());
            // 第 2 轮请求必须回传工具结果消息（role=tool + tool_call_id），否则模型无法续轮
            assertEquals(2, bodies.size());
            boolean hasToolMsg = false;
            for (JsonNode m : MAPPER.readTree(bodies.get(1)).path("messages")) {
                if ("tool".equals(m.path("role").asText(""))) {
                    hasToolMsg = true;
                    assertEquals("call-1", m.path("tool_call_id").asText(""));
                    assertEquals("西湖，国家 5A 级景区", m.path("content").asText(""));
                }
            }
            assertTrue(hasToolMsg, "round 2 请求应含 role=tool 消息: " + bodies.get(1));
        }
    }

    @Test
    void carControlIsTerminalNoLoop() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                int n = calls.incrementAndGet();
                if (n == 1) {
                    // 第 1 次请求返回 car_control 工具调用（默认工具，4 参构造器）
                    return new MockResponse().setBody("{\"choices\":[{\"message\":{\"role\":\"assistant\","
                            + "\"content\":null,\"tool_calls\":[{\"id\":\"call-1\",\"type\":\"function\","
                            + "\"function\":{\"name\":\"car_control\",\"arguments\":"
                            + "\"{\\\"domain\\\":\\\"window\\\",\\\"action\\\":\\\"power_on\\\"}\"}}]}}]}");
                }
                // 若 provider 续轮，第 2 次请求应出现 —— 断言其不会发生
                fail("car_control 必须终局，不应有第 2 次 LLM 调用");
                return new MockResponse();
            }
        });
        server.start();
        try {
            DeepSeekLlmProvider provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test-key",
                    server.url("/").toString(), NoopTelemetryRecorder.INSTANCE);
            Reply r = provider.chat("打开车窗", new SessionContext("s1", "zh", java.util.Map.of()))
                    .get(10, TimeUnit.SECONDS);
            assertEquals("action", r.kind());
            assertEquals("window", r.intent().domain());
            assertEquals("power_on", r.intent().intent());
            assertEquals(1, calls.get()); // 单轮终局，不续轮
        } finally {
            server.shutdown();
        }
    }
}
