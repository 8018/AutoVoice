package com.autovoice.server.evaluation;

import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.app.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigation.NavigationDialogService;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Only the ASR, HTTP model, MCP supplier and websocket transport are synthetic. */
final class NavigationReplayCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T02:00:00Z"),ZoneOffset.UTC);
    private final String backend, caseId, variant, turn;
    private final Input input;
    private final Map<String,Integer> calls = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();

    record Result(String frame, String protocol, Map<String,Integer> sourceCalls) {}
    private record Input(String text, JsonNode arguments, List<JsonNode> fixtures, JsonNode location) {}

    NavigationReplayCapture(String backend, String caseId, String variant) throws IOException {
        this.backend = backend;
        this.caseId = caseId;
        this.variant = variant;
        this.turn = caseId + "-" + variant;
        this.input = input(caseId,variant);
    }

    Result capture() throws Exception {
        var sessions = new SessionRegistry();
        var dialog = new NavigationDialogService(CLOCK,60_000);
        var replies = new CopyOnWriteArrayList<String>();
        var ready = new CompletableFuture<JsonNode>();
        var delivered = new CountDownLatch(1);
        var unexpected = new CopyOnWriteArrayList<String>();
        String protocol;
        var session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getId()).thenReturn(turn);
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(call -> {
            if (call.getArgument(0) instanceof TextMessage message) {
                String raw = message.getPayload();
                var frame = JSON.readTree(raw);
                switch (frame.required("type").asText()) {
                    case "ready" -> ready.complete(frame.required("payload"));
                    case "reply","audio_reply_end" -> { replies.add(raw); delivered.countDown(); }
                    case "decision","asr_turn_started","asr_partial","pending" -> { }
                    default -> { unexpected.add(frame.path("type").asText()); delivered.countDown(); }
                }
            } else unexpected.add("binary");
            return null;
        }).when(session).sendMessage(any());

        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            if (requests.incrementAndGet() != 1 || input.arguments() == null)
                throw new IOException("unexpected model request");
            var tool = Map.of("id","t","type","function","function",Map.of(
                    "name","resolve_navigation","arguments",input.arguments().toString()));
            var message = Map.of("role","assistant","content","已启动导航","tool_calls",List.of(tool));
            return EvaluationTrace.response(chain.request(),JSON.writeValueAsString(
                    Map.of("choices",List.of(Map.of("message",message)))));
        }).build();
        try (var registry = registry();
             var runtime = new AgentExecutionRuntime();
             var model = new DeepSeekLlmProvider(http,"isolated","https://model.invalid/",(id,event)->{},
                     BusinessToolAssembly.businessTools(registry),5000,null,null,runtime)) {
            var service = new NavigationTurnService(true,registry,runtime,CLOCK);
            var online = provider(http,registry,runtime,model,dialog);
            var options = GatewayOptions.builder().navigationTurns(service).navigationDialog(dialog)
                    .safetyTimeoutMs(6000).build();
            try (var gateway = new VoiceGatewayHandler(online,mock(TtsProvider.class),NluService.NONE,sessions,options)) {
                gateway.afterConnectionEstablished(session);
                var caps = List.of(NavigationWire.CAPABILITY,"text_recognition_v1","navigation_route_preview");
                gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("hello",
                        Map.of("client","test","protocolVersion","1.2","capabilities",caps))));
                var hello = ready.get(2,TimeUnit.SECONDS);
                boolean negotiated = false;
                for (var capability : hello.path("capabilities"))
                    if (NavigationWire.CAPABILITY.equals(capability.textValue())) negotiated = true;
                protocol = negotiated ? NavigationWire.CAPABILITY : "legacy";
                assertEquals("classic".equals(backend),negotiated);
                String sid = hello.required("sessionId").asText();
                send(gateway,session,sid,negotiated);
                assertTrue(delivered.await(8,TimeUnit.SECONDS),"no final frame");
                assertFalse(dialog.hasPending(sessions.get(sid)),"unexpected legacy task");
                assertTrue(registry.currentSnapshot().isIdle(),"source lease is still active");
                assertEquals(input.arguments() == null ? 0 : 1,requests.get());
                assertEquals(input.fixtures().size(),reads.get());
            } finally {
                if (online instanceof AutoCloseable closeable) closeable.close();
            }
        }
        assertEquals(List.of(),unexpected);
        assertEquals(1,replies.size());
        var payload = JSON.readTree(replies.getFirst()).required("payload");
        assertEquals(turn,payload.required("segmentId").asText());
        assertFalse(payload.toString().contains("已启动导航"));
        if (payload.has("navigationProposal")) {
            var proposal = payload.required("navigationProposal");
            assertEquals(turn,proposal.required("turnId").asText());
            assertTrue(proposal.required("base").isNull());
            assertStops(proposal.required("stops"));
        }
        return new Result(replies.getFirst(),protocol,Map.copyOf(calls));
    }

    private void assertStops(JsonNode stops) {
        var names = new ArrayList<String>();
        for (var stop : stops) {
            for (var candidate : stop.path("candidates")) names.add(candidate.required("name").asText());
        }
        switch (caseId) {
            case "G01" -> assertEquals(List.of("上海虹桥国际机场T2航站楼"),names);
            case "G02" -> assertEquals(List.of("三亚凤凰国际机场"),names);
            case "G03" -> assertEquals(List.of("星巴克(北京三里屯店)","星巴克(北京西单店)"),names);
            case "G04" -> assertEquals(List.of("北京静交超级充电站"),names);
            case "G05" -> assertEquals(List.of("上海虹桥站","静安寺","外滩"),names);
            case "G09" -> assertEquals(List.of("上海天气博物馆"),names);
            case "G10" -> assertEquals("杭州新闻大厦",stops.at("/0/missing").asText());
            default -> fail("unexpected proposal for " + caseId);
        }
    }

    private OnlineSpeechProvider provider(OkHttpClient http, McpSkillRegistry registry, AgentExecutionRuntime runtime,
                                           LlmProvider model, NavigationDialog dialog) {
        AsrProvider asr = (pcm,ctx) -> input.text();
        if ("stream".equals(variant)) asr = (StreamingAsrProvider)(ctx,sink) -> new StreamingAsrSession() {
            public void append(byte[] pcm) {}
            public void cancel() {}
            public CompletableFuture<String> finish() {
                sink.onTurnEstablished();
                sink.onResult(input.text(),true);
                return CompletableFuture.completedFuture(input.text());
            }
        };
        if ("classic".equals(backend)) return new ClassicBackendConfig().onlineSpeechProvider(asr,model,dialog,
                TravelGuideProvider.NONE,LocationContextEnricher.NONE,BusinessDialogue.NONE);
        var props = new AppConfig.AutovoiceProperties(null,null,
                new AppConfig.AutovoiceProperties.Secrets("","","","offline","","","","offline","test"),null,null,null,null);
        return new OmniBackendConfig().onlineSpeechProvider(http,asr,model,props,registry,new ChatSystemPromptStore(),
                dialog,runtime,TravelGuideProvider.NONE,LocationContextEnricher.NONE,BusinessDialogue.NONE);
    }

    private void send(VoiceGatewayHandler gateway,WebSocketSession session,String sid,boolean negotiated) throws Exception {
        var payload = new LinkedHashMap<String,Object>();
        payload.put("sessionId",sid);
        payload.put("segmentId",turn);
        payload.put("utteranceId",turn);
        if (negotiated) {
            var ctx = JSON.createObjectNode().put("turnId",turn);
            if (input.arguments() == null) {
                ctx.putObject("base").put("taskId","n").put("revision",1).put("interactionId","i");
                ctx.put("expectationId","choice");
            } else ctx.putNull("base");
            payload.put("navigationContext",ctx);
        }
        if ("text".equals(variant)) {
            payload.putAll(Map.of("text",input.text(),"requestId",turn,"language","zh-CN",
                    "inputSource","text","contextVersion",1,"context",Map.of()));
            gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("text_request",payload)));
        } else {
            if (input.location() != null) input.location().fields().forEachRemaining(field -> payload.put(field.getKey(),field.getValue()));
            payload.putAll(Map.of("sampleRate",16000,"channels",1,"encoding","pcm_s16le"));
            gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("audio_start",payload)));
            gateway.handleMessage(session,new BinaryMessage(new byte[]{0,0}));
            gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("audio_end",Map.of("sessionId",sid,"durationMs",1))));
        }
    }

    private McpSkillRegistry registry() {
        var config = new SkillConfig("test","test","","llm","","","","",true,1,List.of("navigation"));
        var platform = new SkillPlatformClient(new OkHttpClient(),"","") {
            public List<SkillConfig> fetchEnabled() { return List.of(config); }
            public String fetchSystemPrompt() { return "offline"; }
            public String fetchChatSystemPrompt() { return ""; }
        };
        var tools = new HashMap<String,FunctionTool>();
        for (String tool : List.of("maps_geo","maps_text_search","maps_around_search"))
            tools.put(tool,new FunctionTool(tool,"","{}"));
        var registry = new McpSkillRegistry(platform,BusinessToolAssembly.dynamicInjector(),new SystemPromptStore(),
                new ChatSystemPromptStore(),60000,5000,(cfg,timeout)->McpToolSession.replay(cfg,tools,(name,args) -> {
                    calls.merge(name,1,Integer::sum);
                    JsonNode item = input.fixtures().get(reads.getAndIncrement());
                    assertEquals(item.required("name").asText(),name);
                    try {
                        var actual = JSON.readTree(args);
                        var expected = item.has("arguments") ? item.required("arguments") : item;
                        assertEquals(expected.required("keywords"),actual.required("keywords"));
                        if (expected.has("location")) assertEquals(expected.get("location"),actual.get("location"));
                    } catch (IOException error) { throw new AssertionError(error); }
                    return item.required("result").toString();
                }),BusinessToolAssembly.capabilities(null,NavigationSearchPolicy.DEFAULT));
        registry.refresh();
        return registry;
    }

    private static JsonNode resource(String path) throws IOException {
        try (var file = NavigationReplayCapture.class.getResourceAsStream(path)) {
            return JSON.readTree(Objects.requireNonNull(file,path));
        }
    }

    private static Input input(String id, String variant) throws IOException {
        String transcript = switch (id) {
            case "G06" -> "第二个";
            case "G08" -> "不要去第二个";
            case "X01" -> "不用导航了。";
            default -> null;
        };
        if (transcript != null) return new Input(transcript,null,List.of(),null);
        if (id.equals("G02") || id.equals("G04")) {
            for (var row : resource("/umbrella-cases.json").required("cases")) {
                if (!id.equals(row.path("caseId").asText())) continue;
                var fixtures = new ArrayList<JsonNode>();
                for (var fixture : row.required("fixtures"))
                    if (fixture.path("source").asText().equals("amap-maps")) fixtures.add(fixture);
                var args = row.at("/modelTurns/0/choices/0/message/tool_calls/0/function/arguments");
                return new Input(row.required("input").asText(),JSON.readTree(args.textValue()),fixtures,row.required("context"));
            }
        }
        String baseline = switch (id) {
            case "A07" -> "G01";
            case "G05" -> "G05-omitted";
            default -> id;
        };
        for (var row : resource("/navigation/baseline.json")) {
            if (!baseline.equals(row.required("caseId").asText())) continue;
            var args = (com.fasterxml.jackson.databind.node.ObjectNode)row.required("toolArgs");
            if ("G05".equals(id) && !"voice".equals(variant)) args.put("routePreviewPreference","AVOID_HIGHWAYS");
            var fixtures = new ArrayList<JsonNode>();
            row.required("sourceFixtures").forEach(fixtures::add);
            return new Input(row.required("utterance").asText(),args,fixtures,null);
        }
        throw new IllegalArgumentException("No offline input for " + id);
    }
}
