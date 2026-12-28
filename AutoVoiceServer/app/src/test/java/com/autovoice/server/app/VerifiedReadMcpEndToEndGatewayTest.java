package com.autovoice.server.app;

import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.skill.RuntimeManifest.*;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.ByteString;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.mock.mockito.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.test.annotation.DirtiesContext;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A02/A12/A13/B05. Only external providers are simulated. The gateway owns the deadline. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "react.verification=enforce", "react.independent-reads=true", "react.weekday-condition=true",
        "react.approved[0].id=datetime-src", "react.approved[0].revision=1",
        "react.approved[0].tool=get_current_datetime", "react.approved[0].tool-revision=1",
        "react.approved[1].id=weather-src", "react.approved[1].revision=1",
        "react.approved[1].tool=maps_weather", "react.approved[1].tool-revision=1",
        "autovoice.secrets.deepseek-api-key=offline", "autovoice.gateway.turn-terminal-enabled=true",
        "autovoice.skill-manager.url=", "autovoice.content-safety.url=", "autovoice.nlu.endpoint=",
        "autovoice.telemetry.enabled=false"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class VerifiedReadMcpEndToEndGatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String D = "get_current_datetime", W = "maps_weather";
    private static final String QUESTION = "明天星期几，如果是周三，再查杭州那天会不会下雨";
    private static final ToolExecutionTraits READ = new ToolExecutionTraits(true, true, false);
    private static final FunctionTool DATE = new FunctionTool(D,"查询日期",
            """
            {"type":"object","properties":{"timezone":{"type":"string"},"offsetDays":{"type":"integer"}}}""",READ);
    private static final FunctionTool WEATHER = new FunctionTool(W,"查询天气",
            """
            {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""",READ);
    private static final Map<String,Integer> NEXT = Map.of("offsetDays",1);
    private static final Map<String,String> CITY = Map.of("city","杭州");

    @TestConfiguration
    static class LocalTransport {
        @Bean(destroyMethod = "shutdown") MockWebServer upstream() throws IOException {
            var local = new MockWebServer();
            local.start();
            return local;
        }

        // Keep BusinessBackendConfig, its real adapter and network interceptors. No external egress.
        @Bean @Primary OkHttpClient isolated(MockWebServer upstream) {
            return new OkHttpClient.Builder().addInterceptor(chain -> chain.proceed(
                    chain.request().newBuilder().url(upstream.url("/model")).build())).build();
        }
    }

    @LocalServerPort int port;
    @Autowired MockWebServer upstream;
    @Autowired McpSkillRegistry registry;
    @MockBean AsrProvider asr;
    @MockBean TtsProvider tts;
    @MockBean SkillPlatformClient platform;
    @MockBean Clock clock;
    @SpyBean LlmProvider business;
    private final List<Reply> candidates = new CopyOnWriteArrayList<>();
    private final List<JsonNode> models = new CopyOnWriteArrayList<>();
    private final List<JsonNode> calls = new CopyOnWriteArrayList<>();
    private final List<JsonNode> frames = new CopyOnWriteArrayList<>();
    private final String sessionSuffix = "-" + UUID.randomUUID();
    private McpTestEndpoint endpoint;
    private final CountDownLatch dateRequested = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final OkHttpClient wsClient = new OkHttpClient();
    private WebSocket ws;
    private volatile boolean wednesday = true;

    @BeforeEach void open() throws Exception {
        when(asr.transcribe(any(),any())).thenReturn(QUESTION);
        when(tts.synthesize(any(),any(),any())).thenReturn(Reply.ofAudio("audio/wav",new byte[]{1}));
        when(clock.instant()).thenAnswer(i -> Instant.parse(wednesday ? "2026-12-15T02:00:00Z" : "2026-12-16T02:00:00Z"));
        doAnswer(i -> {
            @SuppressWarnings("unchecked")
            var candidate = (CompletableFuture<Reply>) i.callRealMethod();
            candidate.thenAccept(candidates::add);
            return candidate;
        }).when(business).chat(anyString(),any(),nullable(String.class),any(StageGate.class));
        upstream.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                try {
                    if (!"/model".equals(request.getPath())) return new MockResponse().setResponseCode(404);
                    if (!"POST".equals(request.getMethod())) return new MockResponse().setResponseCode(405);
                    return infer(JSON.readTree(request.getBody().readUtf8()));
                } catch (Exception e) {
                    return new MockResponse().setResponseCode(500);
                }
            }
        });
        endpoint = new McpTestEndpoint(Set.of("/datetime-src", "/weather-src"), this::mcp);
        var date = new SkillTool("datetime-src", D, 1);
        var weather = new SkillTool("weather-src", W, 1);
        var hash = "a".repeat(64);
        when(platform.fetchPlatformConfig()).thenReturn(new PlatformConfig("rel-1",1,hash,"",List.of(hash),
                "车载助手","",List.of(source(date,DATE),source(weather,WEATHER)),List.of(),
                List.of(new Skill("calendar",1,"datetime","日期","查日期",List.of(date),false),
                        new Skill("umbrella",1,"weather","天气","按城市查天气",List.of(weather),false)),
                List.of(new SkillRoute("datetime","calendar",1),new SkillRoute("weather","umbrella",1)),
                List.of(new SkillGrant("calendar","datetime",List.of(date)),
                        new SkillGrant("umbrella","weather",List.of(weather))),List.of(),
                Map.of(date.key(),1L,weather.key(),1L),Map.of(date.sourceId(),1L,weather.sourceId(),1L)));
        when(platform.fetchEnabled()).thenReturn(List.of(config(date),config(weather)));
        registry.refresh();
        assertEquals("ok",registry.runtimeState().status());
        assertTrue(registry.currentSnapshot().managed());
        ws = wsClient.newWebSocket(new Request.Builder().url("ws://localhost:"+port+"/ws").build(),
                new WebSocketListener() {
                    @Override public void onMessage(WebSocket socket,String text) {
                        try { frames.add(JSON.readTree(text)); }
                        catch (IOException e) { throw new AssertionError(e); }
                    }
                });
        send("hello",Map.of("client","lab","protocolVersion","1.2","sessionId",UUID.randomUUID().toString(),
                "capabilities",List.of("turn_terminal_v1")));
        await().until(() -> !received("ready").isEmpty());
    }

    private static Source source(SkillTool ref, FunctionTool def) {
        return new Source(ref.sourceId(),1,"llm",List.of(),List.of(def),true);
    }

    private SkillConfig config(SkillTool ref) {
        var enabled = JSON.valueToTree(List.of(Map.of("name",ref.toolName(),"enabled",true,
                "readOnly",true,"parallelSafe",true)));
        return new SkillConfig(ref.sourceId(),ref.toolName(),"","llm",endpoint.url("/"+ref.sourceId()),
                "","",enabled.toString(),true,1,List.of());
    }

    private MockResponse infer(JsonNode body) throws IOException {
        models.add(body);
        boolean first = models.size() == 1;
        var function = Map.of("name",first ? D : W,"arguments",JSON.writeValueAsString(first ? NEXT : CITY));
        var call = Map.of("id",first ? "d" : "w","type","function","function",function);
        var message = Map.of("role","assistant","tool_calls",List.of(call));
        return json(Map.of("choices",List.of(Map.of("message",message))));
    }

    private void mcp(HttpExchange exchange, JsonNode body) throws IOException, InterruptedException {
        boolean date = "/datetime-src".equals(exchange.getRequestURI().getPath());
        var def = date ? DATE : WEATHER;
        Object result;
        switch (body.path("method").asText()) {
            case "initialize" -> result = Map.of("protocolVersion",body.at("/params/protocolVersion").asText(),
                    "capabilities",Map.of("tools",Map.of()),"serverInfo",Map.of("name","local","version","1"));
            case "notifications/initialized" -> { exchange.sendResponseHeaders(202, -1); return; }
            case "tools/list" -> result = Map.of("tools",List.of(Map.of("name",def.name(),
                    "description",def.description(),"inputSchema",JSON.readTree(def.parametersJson()))));
            case "tools/call" -> {
                calls.add(body.path("params"));
                if (!def.name().equals(body.at("/params/name").asText())) { exchange.sendResponseHeaders(403, -1); return; }
                if (date) {
                    dateRequested.countDown();
                    if (!release.await(8,TimeUnit.SECONDS)) { exchange.sendResponseHeaders(504, -1); return; }
                }
                var data = date ? Map.of("date",wednesday ? "2026-12-16" : "2026-12-17",
                        "weekday",wednesday ? "星期三" : "星期四","timezone","Asia/Shanghai","offsetDays",1)
                        : Map.of("city","杭州","today","2026-12-15","forecasts",
                            List.of(Map.of("date","2026-12-16","condition","小雨")));
                result = Map.of("isError",false,"content",List.of(Map.of("type","text","text",JSON.writeValueAsString(data))));
            }
            default -> { exchange.sendResponseHeaders(400, -1); return; }
        }
        McpTestEndpoint.reply(exchange, (date ? "date" : "weather") + sessionSuffix, body, result);
    }

    private static MockResponse json(Object body) throws IOException {
        return new MockResponse().setHeader("Content-Type","application/json").setBody(JSON.writeValueAsString(body));
    }

    private void send(String type, Map<String,Object> payload) {
        assertTrue(ws.send(GatewayCodec.encode(type,payload)));
    }

    private List<JsonNode> received(String type) {
        return frames.stream().filter(f -> type.equals(f.path("type").asText())).toList();
    }

    private void start() throws Exception {
        var sid = received("ready").getFirst().at("/payload/sessionId").asText();
        send("audio_start",Map.of("sessionId",sid,"sampleRate",16000,"channels",1,"encoding","pcm_s16le",
                "utteranceId","u","segmentId","seg-u"));
        assertTrue(ws.send(ByteString.of(new byte[16000])));
        send("audio_end",Map.of("sessionId",sid,"durationMs",1000));
        assertTrue(dateRequested.await(8,TimeUnit.SECONDS),() -> "no D. frames="+frames+" model count="+models.size());
        assertEquals(1,models.size());
        assertOnlyTool(0,D);
        assertEquals(JSON.valueToTree(NEXT),calls.getFirst().path("arguments"));
        assertTrue(candidates.isEmpty());
        assertTrue(received("reply").isEmpty());
    }

    private void assertOnlyTool(int index,String name) {
        var tools = models.get(index).path("tools");
        assertEquals(1,tools.size());
        assertEquals(name,tools.at("/0/function/name").asText());
    }

    @ParameterizedTest @ValueSource(booleans = {true,false})
    void verifiedWeekdayGatesWeatherAndDeliversOnlyOneCandidate(boolean matches) throws Exception {
        wednesday = matches;
        start();
        release.countDown();
        await().until(() -> !received("reply").isEmpty());
        await().during(java.time.Duration.ofMillis(250)).until(() ->
                received("reply").size()==1 && received("decision").size()==1 && candidates.size()==1);
        assertTrue(received("pending").size() <= 1);
        assertTrue(received("turn_terminal").isEmpty() && received("error").isEmpty());
        assertTrue(frames.indexOf(received("decision").getFirst()) < frames.indexOf(received("reply").getFirst()));
        assertEquals("llm_reply",received("decision").getFirst().at("/payload/reason").asText());
        var payload = received("reply").getFirst().path("payload");
        assertEquals("text",payload.path("kind").asText());
        assertNull(candidates.getFirst().intent());
        assertEquals(candidates.getFirst().text(),payload.path("text").asText());
        assertEquals(payload.path("text"),payload.path("speakText"));
        assertEquals(matches ? "明天是周三，杭州明天小雨。" : "明天是周四，未查天气。",payload.path("text").asText());
        assertEquals(matches ? List.of(D,W) : List.of(D),calls.stream().map(c -> c.path("name").asText()).toList());
        assertEquals(matches ? 2 : 1,models.size());
        if (matches) {
            assertOnlyTool(1,W);
            assertEquals(JSON.valueToTree(CITY),calls.getLast().path("arguments"));
            var replies = models.getLast().path("messages").findValuesAsText("tool_call_id");
            assertEquals(List.of("d"),replies);
        }
        assertTrue(registry.currentSnapshot().isIdle());
    }

    @Test
    void revokingWeatherDuringDateReadRetainsOnlyTheVerifiedWeekday() throws Exception {
        start();
        registry.revokeCredential("weather-src");
        release.countDown();
        await().during(java.time.Duration.ofMillis(250)).until(() -> received("reply").size()==1
                && received("decision").size()==1 && candidates.size()==1);
        assertTrue(received("pending").size() <= 1);
        assertTrue(received("turn_terminal").isEmpty() && received("error").isEmpty());
        assertEquals(1,models.size());
        assertEquals(List.of(D),calls.stream().map(c -> c.path("name").asText()).toList());
        assertEquals("明天是周三，杭州明天的预报暂时没查到。",candidates.getFirst().text());
        assertEquals(candidates.getFirst().text(),received("reply").getFirst().at("/payload/speakText").asText());
        assertTrue(registry.currentSnapshot().isIdle());
    }

    @Test void cancelWhileDateInFlightCannotStartWeatherOrPublishALateReply() throws Exception {
        start();
        send("cancel_turn",Map.of("segmentId","seg-u","reason","user"));
        await().until(() -> !received("turn_terminal").isEmpty());
        release.countDown();
        await().until(() -> registry.currentSnapshot().isIdle());
        await().during(java.time.Duration.ofMillis(250)).until(() -> candidates.isEmpty()
                && received("decision").isEmpty() && received("reply").isEmpty() && received("error").isEmpty());
        assertEquals(1,received("turn_terminal").size());
        assertEquals("CANCELLED",received("turn_terminal").getFirst().at("/payload/reason").asText());
        assertTrue(received("pending").size() <= 1);
        assertEquals(1,models.size());
        assertEquals(List.of(D),calls.stream().map(c -> c.path("name").asText()).toList());
    }

    @Test void newTextSupersedesDateAndOnlyTheNewQuestionCanDeliver() throws Exception {
        start();
        var sid = received("ready").getFirst().at("/payload/sessionId").asText();
        send("text_request",Map.of("sessionId",sid,"requestId","new","utteranceId","new","segmentId","seg-new",
                "text","明天会下雨吗","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of()));
        await().until(() -> !received("turn_terminal").isEmpty());
        release.countDown();
        await().until(() -> registry.currentSnapshot().isIdle());
        await().during(java.time.Duration.ofMillis(250)).until(() -> received("reply").size()==1
                && received("error").isEmpty() && candidates.size()==1);
        var withdrawal = received("turn_terminal");
        assertEquals(1,withdrawal.size());
        assertEquals("seg-u",withdrawal.getFirst().at("/payload/segmentId").asText());
        assertEquals("SUPERSEDED",withdrawal.getFirst().at("/payload/reason").asText());
        var payload = received("reply").getFirst().path("payload");
        assertEquals("seg-new",payload.path("segmentId").asText());
        assertEquals("请问要查哪个城市的天气？",payload.path("text").asText());
        assertEquals(candidates.getFirst().text(),payload.path("speakText").asText());
        assertEquals(1,models.size());
        assertEquals(List.of(D),calls.stream().map(c -> c.path("name").asText()).toList());
    }

    @AfterEach void close() {
        release.countDown();
        if (ws != null) ws.close(1000,"done");
        wsClient.dispatcher().executorService().shutdown();
        try (var server = endpoint) {
            registry.close();
            if (server != null) server.awaitDeletes("/datetime-src:date" + sessionSuffix, "/weather-src:weather" + sessionSuffix);
        }
    }
}
