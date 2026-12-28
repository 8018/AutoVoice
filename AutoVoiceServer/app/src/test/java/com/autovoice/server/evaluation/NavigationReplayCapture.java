package com.autovoice.server.evaluation;
import com.autovoice.server.contracts.asr.StreamingAsrSession;
import com.autovoice.server.contracts.asr.StreamingAsrProvider;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.businesscatalog.context.LocationContextEnricher;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;

import com.autovoice.server.businesscatalog.TravelGuideProvider;

import com.autovoice.protocol.navigation.NavigationWire;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.app.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.gateway.TurnRecognizer;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.OkHttpClient;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Uses production business, gateway and codec paths with synthetic speech, model, source and socket adapters. */
final class NavigationReplayCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final NavigationReplayEvidence evidence;
    private final String backend, caseId, variant, turn;
    private final Input input;
    private final boolean chatEnabled;
    private final Map<String,Integer> calls = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();

    record Result(String frame, String continuation, String protocol, Map<String,Integer> sourceCalls,
                  Map<String,Integer> additionalSourceCalls, String rejected) {}
    private record Input(String text, JsonNode arguments, List<JsonNode> fixtures, JsonNode location) {}

    NavigationReplayCapture(String backend, String caseId, String variant) throws IOException {
        this(backend, caseId, variant, false);
    }

    NavigationReplayCapture(String backend, String caseId, String variant, boolean chatEnabled) throws IOException {
        this.chatEnabled = chatEnabled;
        this.backend = backend;
        this.caseId = caseId;
        this.variant = variant;
        this.turn = caseId + "-" + variant;
        this.input = input(caseId,variant);
        evidence = new NavigationReplayEvidence(caseId,variant);
    }

    Result capture() throws Exception {
        var sessions = new SessionRegistry();
        var replies = new CopyOnWriteArrayList<String>();
        var ready = new CompletableFuture<JsonNode>();
        var review = new CompletableFuture<String>();
        var rejection = new CompletableFuture<String>();
        Map<String,Integer> initialCalls;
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
                    case "navigation_query_result" -> {
                        if (!review.complete(raw)) unexpected.add("duplicate review");
                    }
                    case "error" -> {
                        if (!rejection.complete(frame.at("/payload/code").asText())) unexpected.add("duplicate error");
                    }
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
             var model = new DeepSeekLlmProvider(com.autovoice.server.navigationmodel.NavigationModelPolicy.INSTANCE,
                     new GatewayModelTransport(http),"isolated","https://model.invalid/",(id,event)->{},
                     BusinessToolAssembly.businessTools(registry),5000,null,null,runtime)) {
            var config = new BusinessBackendConfig();
            var flags = new org.springframework.mock.env.MockEnvironment().withProperty(
                    "autovoice.navigation.proposal-enabled",Boolean.toString(!variant.equals("disabled")));
            var service = variant.equals("legacy-server") ? null : config.navigationTurns(flags,
                    registry,runtime,evidence.clock,evidence.attributes,evidence.charging,config.navigationVerifier());
            var online = provider(registry,runtime,caseId.equals("A06") || caseId.equals("X02")
                    ? safetyModel() : model);
            var options = GatewayOptions.builder().navigationTurns(service)
                    .realtimeChatProvider(chatEnabled ? (context, sink) -> {
                        throw new AssertionError("navigation must not open a realtime chat session");
                    } : null)
                    .authEnabled(true).authDevices(Map.of("fixture","test")).safetyTimeoutMs(6000).build();
            try (var gateway = new VoiceGatewayHandler(online,mock(TtsProvider.class),TurnRecognizer.NONE,sessions,options)) {
                gateway.afterConnectionEstablished(session);
                hello(gateway,session);
                var hello = ready.get(2,TimeUnit.SECONDS);
                boolean negotiated = false;
                boolean chatNegotiated = false;
                for (var capability : hello.path("capabilities")) {
                    if (NavigationWire.CAPABILITY.equals(capability.textValue())) negotiated = true;
                    if ("realtime_chat_v1".equals(capability.textValue())) chatNegotiated = true;
                }
                assertEquals(chatEnabled, chatNegotiated, "chat negotiation");
                protocol = negotiated ? NavigationWire.CAPABILITY : "legacy";
                assertEquals("classic".equals(backend) && !Set.of("legacy-server","legacy-client","disabled").contains(variant),
                        negotiated);
                String sid = hello.required("sessionId").asText();
                if (variant.equals("text-no-task") || variant.equals("preview")) {
                    boolean text = variant.equals("text-no-task");
                    var malformed = text ? Map.of("sessionId",sid,"requestId","bad","segmentId","bad","text",input.text(),
                            "utteranceId","bad","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of())
                            : Map.of("sessionId",sid,"operationId","bad","preference","DEFAULT",
                                    "destination",Map.of("lat",1,"lon",2));
                    gateway.handleMessage(session,new TextMessage(GatewayCodec.encode(
                            text ? "text_request" : "navigation_route_preview",malformed)));
                    assertEquals(text ? "CONTEXT_MISSING" : "UNSUPPORTED_CAPABILITY",rejection.get(2,TimeUnit.SECONDS));
                }
                send(gateway,session,sid,negotiated);
                assertTrue(delivered.await(8,TimeUnit.SECONDS),"no final frame");
                initialCalls = Map.copyOf(calls);
                calls.clear();
                if (caseId.equals("A05") || caseId.equals("G05-M")) {
                    evidence.beforeReview();
                    var proposal = JSON.readTree(replies.getFirst()).at("/payload/navigationProposal");
                    query(gateway,session,sid,proposal,review);
                }
                assertTrue(registry.currentSnapshot().isIdle(),"source lease is still active");
                assertEquals(input.arguments() == null ? 0 : 1,requests.get());
                assertEquals(input.fixtures().size(),reads.get());
                evidence.verifyCalls();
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
        assertEquals(variant.equals("preview") || variant.equals("text-no-task"),rejection.isDone(),"unexpected gateway error");
        return new Result(replies.getFirst(),review.getNow(null),protocol,initialCalls,Map.copyOf(calls),rejection.getNow(null));
    }

    private LlmProvider safetyModel() {
        return (text,context) -> {
            if (caseId.equals("X02")) return CompletableFuture.completedFuture(Reply.ofText("好的。"));
            // A legacy command or forged source must not survive either protected gateway mode.
            var intent = Intent.of("1.0","navigation","navigate",Map.of(
                    "poiname",SlotValue.stringValue("样例"),"lat",SlotValue.number(39.9),"lon",SlotValue.number(116.4)),1.0,
                    variant.equals("forged") ? "navigation.dialog" : "model",null);
            return CompletableFuture.completedFuture(Reply.ofAction(intent,"已启动导航"));
        };
    }

    private void hello(VoiceGatewayHandler gateway,WebSocketSession session) throws Exception {
        var caps = new ArrayList<>(List.of("text_recognition_v1","navigation_route_preview"));
        if (chatEnabled) caps.add("realtime_chat_v1");
        if (!variant.equals("legacy-client")) caps.add(NavigationWire.CAPABILITY);
        gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("hello",
                Map.of("client","test","protocolVersion","1.2","capabilities",caps,
                        "deviceId","fixture","authToken","test"))));
    }

    private void query(VoiceGatewayHandler gateway,WebSocketSession session,String sid,JsonNode proposal,
                       CompletableFuture<String> review) throws Exception {
        if (variant.equals("session")) {
            var other = mock(WebSocketSession.class);
            when(other.isOpen()).thenReturn(true);
            when(other.getId()).thenReturn("other");
            when(other.getAttributes()).thenReturn(new ConcurrentHashMap<>());
            var issued = new CompletableFuture<String>();
            doAnswer(call -> {
                if (call.getArgument(0) instanceof TextMessage message) {
                    var frame = JSON.readTree(message.getPayload());
                    if (frame.path("type").asText().equals("ready"))
                        issued.complete(frame.at("/payload/sessionId").asText());
                    else if (frame.path("type").asText().equals("navigation_query_result"))
                        assertTrue(review.complete(message.getPayload()));
                    else fail("unexpected second-session frame");
                }
                return null;
            }).when(other).sendMessage(any());
            gateway.afterConnectionEstablished(other);
            hello(gateway,other);
            session = other;
            var previous = sid;
            sid = issued.get(2,TimeUnit.SECONDS);
            assertNotEquals(previous,sid);
        }
        var request = new LinkedHashMap<String,Object>();
        request.put("sessionId",sid);
        request.put("operationId","review");
        request.put("queryRef",proposal.required("queryRef").asText());
        request.put("navigationContext",Map.of("turnId","review","base",
                Map.of("taskId","task","revision",2,"interactionId","selection"),"expectationId","expect-2"));
        if (caseId.equals("G05-M")) {
            request.put("action","REFINE");
            request.put("stopIds",List.of(proposal.at("/stops/1/stopId").asText()));
            request.put("refinement","静安寺");
        } else {
            request.put("action","REVALIDATE");
            request.put("stopIds",List.of(proposal.at("/stops/0/stopId").asText()));
            request.put("candidateIds",List.of(proposal.at("/stops/0/candidates/0/id").asText()));
            request.put("evidenceRefs",List.of(proposal.at("/stops/0/candidates/0/evidenceRef").asText()));
        }
        gateway.handleMessage(session,new TextMessage(GatewayCodec.encode("navigation_query",request)));
        var response = JSON.readTree(review.get(8,TimeUnit.SECONDS)).required("payload");
        for (var field : List.of("sessionId","operationId","action","queryRef","navigationContext"))
            assertEquals(JSON.valueToTree(request.get(field)),response.required(field),field);
        String status = switch (variant) {
            case "voice","attribute-valid","charging-valid" -> "VALID";
            case "session","attribute-expired","charging-expired" -> "EXPIRED";
            case "attribute-unavailable","charging-unavailable" -> "UNAVAILABLE";
            case "position","remaining","vehicle","attribute-changed","charging-changed" -> "CHANGED";
            default -> throw new IllegalArgumentException("unknown review variant " + variant);
        };
        assertEquals(status,response.required("status").asText());
        if (caseId.equals("G05-M")) {
            var refined = response.required("resolution");
            assertNotEquals(proposal.get("queryRef"),refined.get("queryRef"));
            assertEquals(proposal.get("requirements"),refined.get("requirements"));
            assertEquals(1,refined.required("stops").size());
            assertEquals(proposal.at("/stops/1/stopId"),refined.at("/stops/0/stopId"));
            assertEquals("静安寺",refined.at("/stops/0/candidates/0/name").asText());
        } else if (status.equals("VALID")) {
            assertEquals(JSON.valueToTree(request.get("evidenceRefs")),response.get("evidenceRefs"));
        }
    }

    private void assertStops(JsonNode stops) {
        var names = new ArrayList<String>();
        for (var stop : stops) {
            for (var candidate : stop.path("candidates")) names.add(candidate.required("name").asText());
        }
        switch (caseId) {
            case "G01","A01","A07","A08" -> assertEquals(List.of("上海虹桥国际机场T2航站楼"),names);
            case "G02" -> assertEquals(List.of("三亚凤凰国际机场"),names);
            case "G03" -> assertEquals(List.of("星巴克(北京三里屯店)","星巴克(北京西单店)"),names);
            case "G04" -> assertEquals(List.of("北京静交超级充电站"),names);
            case "G05","G05-P" -> assertEquals(List.of("上海虹桥站","静安寺","外滩"),names);
            case "G05-M" -> {
                assertEquals(List.of("上海虹桥站","外滩"),names);
                assertEquals("上海静安寺",stops.at("/1/missing").asText());
            }
            case "G06","G07","G08" -> assertEquals(List.of("地点A","地点B","地点C"),names);
            case "A02" -> {
                assertEquals("home",stops.at("/0/savedRef").asText());
                if (variant.equals("mixed")) assertEquals("work",stops.at("/1/savedRef").asText());
                assertTrue(names.isEmpty());
            }
            case "A03","A04" -> assertEquals(List.of("地点A"),names);
            case "A05" -> assertEquals(List.of(variant.startsWith("attribute-") ? "公开测试咖啡厅" : "北京南站"),names);
            case "G09" -> assertEquals(List.of("上海天气博物馆"),names);
            case "G10" -> assertEquals("杭州新闻大厦",stops.at("/0/missing").asText());
            default -> fail("unexpected proposal for " + caseId);
        }
    }

    private OnlineSpeechProvider provider(McpSkillRegistry registry, AgentExecutionRuntime runtime,
                                           LlmProvider model) {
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
        if ("classic".equals(backend)) return new ClassicBackendConfig().onlineSpeechProvider(asr,model,
                TravelGuideProvider.NONE,LocationContextEnricher.NONE,BusinessDialogue.NONE,chatEnabled);
        var props = new AppConfig.AutovoiceProperties(null,null,
                new AppConfig.AutovoiceProperties.Secrets("","","","offline","","","","offline","test"),null,null,null,null);
        return new OmniBackendConfig().onlineSpeechProvider(asr,model,props,registry,new ChatSystemPromptStore(),
                runtime,TravelGuideProvider.NONE,LocationContextEnricher.NONE,BusinessDialogue.NONE);
    }

    private void send(VoiceGatewayHandler gateway,WebSocketSession session,String sid,boolean negotiated) throws Exception {
        var payload = new LinkedHashMap<String,Object>();
        payload.put("sessionId",sid);
        payload.put("segmentId",turn);
        payload.put("utteranceId",turn);
        if (negotiated) {
            var ctx = JSON.createObjectNode().put("turnId",turn);
            if (input.arguments() == null && Set.of("G06","G08","X01","X02").contains(caseId)
                    && !evidence.attributes.supports(input.text())) {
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
        var platform = new SkillPlatformClient("","") {
            public List<SkillConfig> fetchEnabled() { return List.of(config); }
            public String fetchSystemPrompt() { return "offline"; }
            public String fetchChatSystemPrompt() { return ""; }
        };
        var tools = new HashMap<String,FunctionTool>();
        for (String tool : List.of("maps_geo","maps_text_search","maps_around_search"))
            tools.put(tool,new FunctionTool(tool,"","{}"));
        if (variant.startsWith("tools-")) {
            int count = Integer.parseInt(variant.substring("tools-".length()));
            for (int i=1; i<count; i++) tools.put("other_"+i,new FunctionTool("other_"+i,"","{}"));
        }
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
                }),BusinessToolAssembly.capabilities(variant.equals("source") ? (gate,tool,args,unused) -> {
                    assertEquals("maps_text_search",tool);
                    calls.merge(tool,1,Integer::sum);
                    return input.fixtures().get(reads.getAndIncrement()).required("result").toString();
                } : null,NavigationSearchPolicy.DEFAULT));
        registry.refresh();
        if (variant.startsWith("tools-")) {
            var names = registry.enabledToolSpecs().stream().map(FunctionTool::name).toList();
            assertTrue(names.contains("resolve_navigation"));
            assertEquals(variant.equals("tools-9"),names.contains("mcp_tools_execute"));
        }
        return registry;
    }

    private static JsonNode resource(String path) throws IOException {
        try (var file = NavigationReplayCapture.class.getResourceAsStream(path)) {
            return JSON.readTree(Objects.requireNonNull(file,path));
        }
    }

    private static Input input(String id, String variant) throws IOException {
        if (id.equals("A02")) {
            boolean mixed = variant.equals("mixed");
            var args = JSON.createObjectNode();
            var names = args.putArray("destinations").add("家");
            if (mixed) names.add("公司");
            return new Input(mixed ? "先回家再去公司" : "导航回家",args,List.of(),null);
        }
        String transcript = switch (id) {
            case "G06","G08" -> switch (variant) {
                case "voice","text" -> id.equals("G06") ? "第二个" : "不要去第二个";
                case "search" -> "找样例";
                default -> "导航到样例";
            };
            case "G07","A03","A04","A06" -> "导航到样例";
            case "A05" -> variant.startsWith("attribute-") ? "去现在营业的咖啡厅" : "去北京南站，到达至少20%电量";
            case "X01" -> variant.equals("stop") ? "结束导航" : "不用导航了。";
            case "X02" -> "结束这次语音对话";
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
            case "A01","A07","A08" -> "G01";
            case "G05","G05-M","G05-P" -> "G05-omitted";
            default -> id;
        };
        for (var row : resource("/navigation/baseline.json")) {
            if (!baseline.equals(row.required("caseId").asText())) continue;
            var args = (ObjectNode)row.required("toolArgs");
            if ("G05".equals(id) && !"voice".equals(variant)) args.put("routePreviewPreference","AVOID_HIGHWAYS");
            var fixtures = new ArrayList<JsonNode>();
            row.required("sourceFixtures").forEach(fixtures::add);
            if (id.equals("G05-M")) {
                fixtures.add(fixtures.get(1));
                ObjectNode missing = fixtures.get(1).deepCopy();
                args.withArray("destinations").set(1,JSON.getNodeFactory().textNode("上海静安寺"));
                missing.put("keywords","上海静安寺");
                missing.putObject("result").putArray("pois");
                fixtures.set(1,missing);
                return new Input("先去上海虹桥站，再去上海静安寺，最后到外滩，别走高速。",args,fixtures,null);
            }
            return new Input(id.equals("G05-P") ? "只看看从上海虹桥站到静安寺再到外滩的路线，不走高速" :
                    row.required("utterance").asText(),args,fixtures,null);
        }
        throw new IllegalArgumentException("No offline input for " + id);
    }
}
