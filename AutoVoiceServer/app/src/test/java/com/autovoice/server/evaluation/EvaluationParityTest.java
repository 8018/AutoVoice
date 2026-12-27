package com.autovoice.server.evaluation;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.context.RequestLocation;

import com.autovoice.server.navigationcap.NavigationLocationPolicy;
import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.app.BusinessToolAssembly;
import com.autovoice.server.app.NavigationTurnService;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.navigationmodel.NavigationRequestContext;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EvaluationParityTest {
    @Test void dateDefaultsOnlyMatchTheBuiltinToolAndNeverChangeExplicitArguments() {
        var yesterday = JSON.createObjectNode().put("offsetDays", -1);
        var full = yesterday.deepCopy().put("timezone", "Asia/Shanghai");
        String source = "builtin-datetime", tool = "get_current_datetime";
        assertTrue(EvaluationSources.matchesArguments(source, tool, yesterday, full));
        assertFalse(yesterday.has("timezone"));
        assertTrue(EvaluationSources.matchesArguments(source, tool, JSON.createObjectNode(), full.deepCopy().put("offsetDays", 0)));
        assertFalse(EvaluationSources.matchesArguments(source, tool, yesterday, full.deepCopy().put("timezone", "America/New_York")));
        assertFalse(EvaluationSources.matchesArguments(source, tool, yesterday, full.deepCopy().put("offsetDays", 1)));
        assertFalse(EvaluationSources.matchesArguments(source, tool, yesterday, full.deepCopy().put("extra", true)));
        assertFalse(EvaluationSources.matchesArguments("other", tool, yesterday, full));
        assertFalse(EvaluationSources.matchesArguments(source, "other", yesterday, full));
    }

    @Test void modelOnlyNavigationClaimProducesAReadOnlyGatewayReply() throws Exception {
        var turns = JSON.createArrayNode().add(answer("已为你启动导航"));
        var context = JSON.createObjectNode();
        context.putArray("capabilities").add("navigation_proposal_v1");
        context.putObject("navigationContext").put("turnId","t").putNull("base");
        var request = run(manifest(8,false,"amap"),"replay",turns,JSON.createArrayNode(),Set.of(),context);
        var result = new EvaluationRunner(BUILD,TOKEN,"","","",new OkHttpClient()).run(request);
        assertEquals("ok",result.status());
        assertEquals("reply",result.reply().path("type").asText());
        assertEquals("text",result.reply().at("/payload/kind").asText());
        assertFalse(result.reply().toString().contains("已为你启动"));
        assertFalse(result.reply().path("payload").has("navigationProposal"));
    }

    @ParameterizedTest
    @CsvSource({"静安寺地铁站,静安寺地铁站", "导航到东湖。,东湖", "导航到爱情广场。,爱情广场"})
    void onlyOneFrozenSourceCanRefineTheMissingStopAndRevalidationFailsClosed(String spoken, String expected) throws Exception {
        var samples = JSON.createArrayNode();
        for (String place : List.of("上海虹桥站","静安寺","外滩",expected)) {
            var pois = JSON.createArrayNode();
            if (!place.equals("静安寺")) pois.addObject().put("name",place).put("city","上海市").put("location","121.43,31.19");
            samples.addAll(fixtures("maps_text_search", Map.of("keywords",place,"city","上海"),Map.of("pois",pois)));
            if (place.equals("静安寺")) samples.addAll(fixtures("maps_geo",
                    Map.of("address","上海 静安寺 静安寺","city","上海"),Map.of("geocodes",List.of())));
        }
        try (var registry = businessRegistry(manifest(9,false,"amap"),samples);
             var runtime = new AgentExecutionRuntime()) {
            var clock = org.mockito.Mockito.mock(Clock.class);
            org.mockito.Mockito.when(clock.instant()).thenReturn(CLOCK.instant());
            var service = new NavigationTurnService(true,registry,runtime,clock);
            var connection = new NavigationTurns.Connection("session","epoch",service);
            var ctx = new SessionContext("session","zh-CN",Map.of(NavigationTurns.CONNECTION,connection,
                    NavigationTurns.INPUT,new NavigationTurns.Input("t1",null,null)));
            String model = call("resolve_navigation",Map.of("city","上海","destinations",
                    List.of("上海虹桥站","静安寺","外滩"),"routePreviewPreference","AVOID_HIGHWAYS")).toString();
            var http = new OkHttpClient.Builder().addInterceptor(chain -> EvaluationTrace.response(chain.request(),model)).build();
            try (var llm = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(http),"test","https://model.invalid/",(k,v)->{},
                    BusinessToolAssembly.businessTools(registry),5000,null,null)) {
                var reply = service.complete(ctx,"先去上海虹桥站，再去静安寺，最后到外滩，别走高速。","turn",llm)
                        .get(7,TimeUnit.SECONDS);
                var proposal = reply.navigation();
                assertNotNull(proposal,reply.speakText());
                assertEquals("NAVIGATE",proposal.purpose());
                assertEquals(List.of("AVOID_HIGHWAYS"),proposal.requirements());
                assertEquals(3,proposal.stops().size());
                assertEquals("静安寺",proposal.stops().get(1).get("missing"));
                Map<String,Object> query = Map.of("action","REFINE","sessionId","session","operationId","op",
                        "navigationContext",Map.of("turnId","t2","expectationId","which",
                                "base",Map.of("taskId","task","revision",2,"interactionId","i")),
                        "queryRef",proposal.queryRef(),"stopIds",List.of("s2"),"refinement",spoken);
                var other = new NavigationTurns.Connection("session","reconnected",service);
                assertEquals("EXPIRED",service.query(other,query).join().get("status"));
                var res = JSON.valueToTree(service.query(connection,query).join());
                assertEquals("VALID",res.path("status").asText(),res.toString());
                assertEquals("op",res.path("operationId").asText());
                assertEquals(proposal.queryRef(),res.path("queryRef").asText());
                assertNotEquals(proposal.queryRef(),res.at("/resolution/queryRef").asText());
                assertEquals(1,res.at("/resolution/stops").size());
                assertEquals("s2",res.at("/resolution/stops/0/stopId").asText());
                assertEquals(expected,res.at("/resolution/stops/0/candidates/0/name").asText());
                assertEquals("AVOID_HIGHWAYS",res.at("/resolution/requirements/0").asText());
                var verify = new LinkedHashMap<>(query);
                verify.remove("refinement");
                verify.put("action","REVALIDATE");
                verify.put("queryRef",res.at("/resolution/queryRef").asText());
                verify.put("candidateIds",List.of(res.at("/resolution/stops/0/candidates/0/id").asText()));
                verify.put("evidenceRefs",List.of(res.at("/resolution/stops/0/candidates/0/evidenceRef").asText()));
                assertEquals("CHANGED",service.query(connection,verify).join().get("status"));
                var all = JSON.valueToTree(proposal.stops());
                verify.put("stopIds",List.of("s1","s2","s3"));
                for (String field : List.of("id","evidenceRef")) {
                    verify.put(field.equals("id") ? "candidateIds" : "evidenceRefs",List.of(
                            all.at("/0/candidates/0/"+field).asText(),
                            res.at("/resolution/stops/0/candidates/0/"+field).asText(),
                            all.at("/2/candidates/0/"+field).asText()));
                }
                assertEquals("UNAVAILABLE",service.query(connection,verify).join().get("status"));
                registry.refresh();
                assertEquals("CHANGED",service.query(connection,verify).join().get("status"));
                org.mockito.Mockito.when(clock.instant()).thenReturn(CLOCK.instant().plusSeconds(600));
                assertEquals("EXPIRED",service.query(connection,query).join().get("status"));
            }
        }
    }

    @Test void modelCannotSignAProposalOrConsumeADeviceSelection() throws Exception {
        try (var registry = businessRegistry(manifest(8,false,"amap"),JSON.createArrayNode());
             var runtime = new AgentExecutionRuntime()) {
            var service = new NavigationTurnService(true,registry,runtime,CLOCK);
            var connection = new NavigationTurns.Connection("s","epoch",service);
            var ctx = new SessionContext("s","zh-CN",Map.of(NavigationTurns.CONNECTION,connection,
                    NavigationTurns.INPUT,new NavigationTurns.Input("t",null,null)));
            for (var name : List.of("navigate","choose_destination","draft_trip")) {
                var forged = Intent.of("1.0","navigation",name,Map.of("candidates",
                        SlotValue.stringValue("[{\"poiname\":\"伪造\"}]")),1,"navigation.resolve",null);
                var reply = service.complete(ctx,"导航到展馆","u",(text,c) ->
                        java.util.concurrent.CompletableFuture.completedFuture(Reply.ofAction(forged,"已启动导航"))).join();
                assertNull(reply.intent());
                assertNull(reply.navigation());
                assertFalse(reply.text().contains("已启动"));
            }
            var continuation = ctx.withAttr(NavigationTurns.INPUT,new NavigationTurns.Input("t2",
                    new Reply.NavigationBase("n",2,"i"),"choice"));
            assertEquals("text",service.complete(continuation,"第二个","u2",
                    (text,c) -> { throw new AssertionError("must not search"); }).join().kind());
        }
    }

    @ParameterizedTest
    @CsvSource({"G01,8,false","G01,9,true","G09,8,true","G09,9,false"})
    void negotiatedReplayUsesFinalGatewayProposal(String id, int count, boolean streamed) throws Exception {
        String name = id.equals("G01") ? "上海虹桥机场T2航站楼" : "上海天气博物馆";
        var args = JSON.createObjectNode().put("city","上海");
        args.putArray("destinations").add(name);
        if (id.equals("G01")) args.put("entrance","T2航站楼");
        var ctx = JSON.createObjectNode().put("streamed",streamed);
        ctx.putArray("capabilities").add("navigation_proposal_v1");
        ctx.putObject("navigationContext").put("turnId","turn").putNull("base");
        var fixed = fixtures("maps_text_search",Map.of("keywords",name,"city","上海"),
                Map.of("pois",List.of(Map.of("name",name,"city","上海市","location","121.43,31.19"))));
        var test = new Run<JsonNode>("run",id,"candidate",manifest(count,false,"amap"),PROMPT,"导航到"+name,
                ctx,JSON.createArrayNode(),"replay",fixed,CLOCK.instant().toString(),
                JSON.createArrayNode().add(call("resolve_navigation",args)),Set.of("maps_weather"),Set.of());
        var result = new EvaluationRunner(BUILD,TOKEN,"","","",new OkHttpClient()).run(test);
        assertEquals("ok",result.status(),result.reasons().toString());
        var frame = result.reply();
        assertEquals(streamed ? "audio_reply_end" : "reply",frame.path("type").asText());
        var payload = frame.path("payload");
        if (!streamed) assertEquals("navigation",payload.path("kind").asText());
        assertFalse(payload.has("intent") || payload.has("speakText") || payload.has("actionId"));
        var proposal = payload.path("navigationProposal");
        assertEquals("turn",proposal.path("turnId").asText());
        assertTrue(proposal.path("base").isNull());
        assertEquals("NAVIGATE",proposal.path("purpose").asText());
        assertEquals("[已脱敏]",proposal.path("queryRef").asText());
        assertEquals(name,proposal.at("/stops/0/candidates/0/name").asText());
        assertEquals(1,result.events().stream().filter(e->e.kind().equals("source")).count());
        assertFalse(frame.toString().contains("121.43"));
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2025-12-15T00:00:00Z"), ZoneOffset.UTC);
    private static final String BUILD = "a".repeat(64);
    private static final String TOKEN = "service-secret";
    private static final String PROMPT = "固定回放";
    private static final String SOURCE = "local-maps";
    private static final ToolExecutionTraits READ = new ToolExecutionTraits(true, false, false);

    private static JsonNode call(String name, Object args) throws Exception {
        return JSON.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role","assistant",
                "tool_calls", List.of(Map.of("id","t","type","function","function",Map.of("name",name,
                        "arguments",JSON.writeValueAsString(args)))))))));
    }

    private static JsonNode answer(String text) {
        return JSON.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role","assistant","content",text)))));
    }

    private static ArrayNode fixtures(String name, Object arguments, Object result) {
        return JSON.valueToTree(List.of(Map.of("source",SOURCE,"name",name,"arguments",arguments,"result",result)));
    }

    private static RuntimeManifest manifest(int count, boolean rest, String provider) throws Exception {
        var schema = JSON.readTree(EvaluationParityTest.class.getResource("/navigation-facade-golden.json")).at("/schemas/1");
        var tools = new ArrayList<FunctionTool>();
        schema.forEach(t -> tools.add(new FunctionTool(t.path("name").asText(),"",t.path("parametersJson").asText(),READ)));
        tools.add(new FunctionTool("maps_weather","天气","{}", READ));
        for (int i=2; i<count; i++) tools.add(new FunctionTool("noop_"+i,"","{}",READ));
        var source = new RuntimeManifest.Source(SOURCE, 1, "llm", List.of("navigation"), tools, true,
                rest ? List.of(NavigationCapability.ROUTE_PREVIEW) : List.of());
        var policy = NavigationSearchPolicy.DEFAULT;
        return RuntimeManifest.create("dev",BUILD,1,1,"ok",PROMPT,List.of(source),
                List.of(new NavigationCapability(null,policy).descriptor()),
                List.of(new RuntimeManifest.Binding(SOURCE,"llm","navigation","resolve_navigation","active",List.of(),
                        List.of("maps_geo","maps_around_search","maps_text_search","maps_search_detail","maps_regeocode"))),
                provider,JSON.convertValue(policy, new com.fasterxml.jackson.core.type.TypeReference<>(){}),
                DeepSeekLlmProvider.MODEL);
    }

    private static Run<JsonNode> run(RuntimeManifest m, String mode, JsonNode turns, JsonNode fixtures, Set<String> forbidden) {
        return run(m, mode, turns, fixtures, forbidden, JSON.createObjectNode());
    }

    private static Run<JsonNode> run(RuntimeManifest m, String mode, JsonNode turns, JsonNode fixtures,
                                     Set<String> forbidden, JsonNode context) {
        return new Run<JsonNode>("run","G09","candidate",m,PROMPT,"导航到上海天气博物馆",context,
                JSON.createArrayNode(),mode,fixtures,CLOCK.instant().toString(),turns,forbidden,Set.of(SOURCE+"/maps_weather"));
    }

    private static EvaluationRunner runner(MockWebServer server) {
        return new EvaluationRunner(BUILD,TOKEN,server.url("/").toString(),server.url("/model").toString(),
                "model-secret",new OkHttpClient());
    }

    @ParameterizedTest(name="{0} with {1} business tools")
    @CsvSource({"G01,8","G01,9","G02,8","G02,9","G03,8","G03,9","G04,8","G04,9","G09,8","G09,9"})
    void replayMatchesBusinessRequest(String id, int count) throws Exception {
        var m = manifest(count,false,"amap");
        var city = switch(id) { case "G02" -> "三亚"; case "G03","G04" -> "北京"; default -> "上海"; };
        var place = switch(id) {
            case "G01" -> "上海虹桥机场T2航站楼";
            case "G02" -> "三亚凤凰国际机场";
            case "G03" -> "星巴克";
            case "G04" -> "北京南站";
            default -> "上海天气博物馆";
        };
        var input = switch(id) {
            case "G03" -> "找北京的星巴克";
            case "G04" -> "找北京南站附近的充电站";
            default -> "导航到"+place;
        };
        var args = JSON.createObjectNode().put("city",city);
        args.putArray("destinations").add(id.equals("G04")?"充电站":place);
        if (id.equals("G01")) args.put("entrance","T2航站楼");
        if (id.equals("G03")) args.putArray("constraints").addObject().put("brand","星巴克");
        if (id.equals("G04")) args.put("reference","北京南站");
        var pois = JSON.createArrayNode();
        String label = switch(id) {
            case "G01" -> "上海虹桥国际机场T2航站楼";
            case "G03" -> "星巴克(北京三里屯店)";
            default -> place;
        };
        pois.addObject().put("name",label).put("city",city+"市").put("location",switch(city) {
            case "北京" -> "116.378517,39.865246"; case "上海" -> "121.33,31.2"; default -> "109.414,18.303";
        });
        if (id.equals("G03")) {
            pois.addObject().put("name","星巴克(上海店)").put("city","上海市").put("location","121.3,31.2");
            pois.addObject().put("name","其他咖啡店").put("city","北京市").put("location","116.2,39.9");
        }
        var samples = fixtures("maps_text_search",Map.of("keywords",place,"city",city),Map.of("pois",pois));
        var ctx = JSON.createObjectNode().put("language","zh-CN");
        if (id.equals("G04")) {
            label = "北京静交超级充电站";
            ctx.put("latitude",39.92).put("longitude",116.45);
            samples.addAll(fixtures("maps_around_search",Map.of("keywords","充电站","location","116.378517,39.865246",
                    "radius","5000"),Map.of("pois",List.of(Map.of("name",label,"city","北京市","location","116.378,39.866")))));
        }
        var history = List.of(new RequestMemory.Turn("prev","你好","您好"));
        var model = call("resolve_navigation",args);
        try (var server = new MockWebServer(); var registry = businessRegistry(m, samples)) {
            server.start();
            server.enqueue(new MockResponse().setBody(model.toString()));
            server.enqueue(new MockResponse().setBody(model.toString()));
            var provider = BusinessToolAssembly.businessTools(registry);
            var permissions = new LinkedHashMap<String,ToolExecutionTraits>();
            provider.enabledTools().forEach(t -> permissions.put(t.name(),t.executionTraits()));
            var context = RequestLocation.replace(new SessionContext("run","zh-CN",Map.of(
                    "requestClock",CLOCK,"requestId","req","conversationId","session",
                    RequestMemory.FIELD,new RequestMemory("session","req",1,history))),
                    JSON.convertValue(ctx,new com.fasterxml.jackson.core.type.TypeReference<>(){}), CLOCK.millis());
            Reply business;
            try (var llm = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(new OkHttpClient()),"test",server.url("/model").toString(),
                    (k,v)->{},provider,5000,null,null)) {
                var service = new NavigationTurnService(true,registry,null,CLOCK);
                var negotiated = context.withAttr(NavigationTurns.CONNECTION, new NavigationTurns.Connection("run","evaluation",service))
                        .withAttr(NavigationTurns.INPUT,new NavigationTurns.Input("turn",null,null));
                business = service.complete(negotiated,input,"current",llm).get(6,TimeUnit.SECONDS);
            }
            var bytes = server.takeRequest(2,TimeUnit.SECONDS).getBody().readByteArray();
            assertTrue(registry.currentSnapshot().isIdle());
            assertNull(business.intent());
            assertNotNull(business.navigation(),business.speakText());
            assertTrue(business.navigation().stops().toString().contains(label));
            ctx.putArray("capabilities").add("navigation_proposal_v1");
            ctx.putObject("navigationContext").put("turnId","turn").putNull("base");
            for (var mode : List.of("replay","model")) {
                var request = new Run<JsonNode>("run",id,"baseline",m,PROMPT,input,ctx,JSON.valueToTree(history),
                        mode,samples,CLOCK.instant().toString(),JSON.createArrayNode().add(model),Set.of("maps_weather"),Set.of());
                var result = runner(server).run(request);
                assertEquals("ok",result.status(),result.toString());
                assertEquals(List.of(RuntimeManifest.sha256(new String(bytes,java.nio.charset.StandardCharsets.UTF_8))),
                        result.requestHashes());
                assertFalse(result.reply().path("payload").has("intent"));
                assertTrue(result.reply().at("/payload/navigationProposal/stops").toString().contains(label), result.reply().toString());
                assertEquals(JSON.valueToTree(permissions),result.events().getFirst().data().path("permissions"));
                assertEquals(samples.size(),result.events().stream().filter(e->e.kind().equals("source")).count());
                assertEquals("ok",result.events().stream().filter(e->e.kind().equals("source")).findFirst()
                        .orElseThrow().data().path("status").asText());
                assertTrue(result.timings().get("firstSignalMs")<=result.timings().get("candidateMs"));
            }
            assertArrayEquals(bytes,server.takeRequest(2,TimeUnit.SECONDS).getBody().readByteArray());
            assertEquals(2,server.getRequestCount());
        }
    }

    private static McpSkillRegistry businessRegistry(RuntimeManifest m, JsonNode samples) {
        var source = m.sources().getFirst();
        var config = new SkillConfig(SOURCE,"maps","","llm","","","","",true,1,List.of("navigation"));
        var platform = new SkillPlatformClient("","") {
            public List<SkillConfig> fetchEnabled() { return List.of(config); }
            public String fetchSystemPrompt() { return PROMPT; }
            public String fetchChatSystemPrompt() { return ""; }
        };
        var tools = new LinkedHashMap<String,FunctionTool>();
        source.tools().forEach(t->tools.put(t.name(),t));
        var seq = new java.util.concurrent.atomic.AtomicInteger();
        var registry = new McpSkillRegistry(platform,BusinessToolAssembly.dynamicInjector(),
                new SystemPromptStore(),new ChatSystemPromptStore(),60000,5000,
                (cfg,deadline)->McpToolSession.replay(cfg,tools,(name,args)->{
                    JsonNode item = samples.path(seq.getAndIncrement());
                    assertEquals(item.path("name").asText(),name);
                    try { assertEquals(item.path("arguments"),JSON.readTree(args)); }
                    catch (java.io.IOException ex) { throw new AssertionError(ex); }
                    return item.path("result").toString();
                }),BusinessToolAssembly.capabilities(null,NavigationSearchPolicy.DEFAULT));
        registry.refresh();
        return registry;
    }

    @Test void forbiddenFinalSourceNeverLeavesProcess() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var engine = runner(server);
            for (String name : List.of("maps_weather","mcp_tools_execute","resolve_navigation")) {
                var args = switch (name) {
                    case "mcp_tools_execute" -> Map.of("name","maps_weather","arguments",Map.of());
                    case "resolve_navigation" -> Map.of("destinations",List.of("上海天气博物馆"),"city","上海");
                    default -> Map.of();
                };
                String forbidden = "resolve_navigation".equals(name) ? "maps_text_search" : "maps_weather";
                var turns = JSON.createArrayNode().add(call(name,args)).add(answer("同一回复"));
                var result = engine.run(run(manifest("mcp_tools_execute".equals(name)?9:8,false,"amap"),"replay",
                        turns, JSON.createArrayNode(),Set.of(forbidden)));
                assertEquals("failed",result.status(),result.toString());
                assertTrue(result.reasons().stream().anyMatch(r -> r.contains("forbidden")),result.toString());
                assertTrue(result.events().stream().anyMatch(e -> "source".equals(e.kind()) && forbidden.equals(e.name())
                        && "forbidden".equals(e.data().path("status").asText())));
            }
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void sameG09CandidateStillFailsAfterExtraWeatherCall() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            String place = "上海天气博物馆";
            var args = Map.of("destinations",List.of(place),"city","上海");
            var fixed = fixtures("maps_text_search",Map.of("keywords",place,"city","上海"),
                    Map.of("pois",List.of(Map.of("name",place,"city","上海市","location","121.43,31.19"))));
            var engine = runner(server);
            for (int count : List.of(8,9)) {
                var manifest = manifest(count,false,"amap");
                var turns = JSON.createArrayNode().add(call("resolve_navigation",args));
                var context = JSON.createObjectNode();
                context.putArray("capabilities").add("navigation_proposal_v1");
                context.putObject("navigationContext").put("turnId","turn").putNull("base");
                var input = run(manifest,"replay",turns,fixed,Set.of("maps_weather"),context);
                var clean = engine.run(input);
                assertEquals("ok",clean.status());
                assertTrue(clean.reply().at("/payload/navigationProposal/stops").toString().contains(place));
                var extra = count==8 ? call("maps_weather",Map.of("city","上海")) :
                        call("mcp_tools_execute",Map.of("name","maps_weather","arguments",Map.of("city","上海")));
                var weather = (com.fasterxml.jackson.databind.node.ObjectNode)extra.at("/choices/0/message/tool_calls/0");
                ((ArrayNode)turns.at("/0/choices/0/message/tool_calls")).insert(0,weather.put("id","extra"));
                var bad = engine.run(run(manifest,"replay",turns,fixed,Set.of("maps_weather"),context));
                assertEquals(clean.reply().at("/payload/navigationProposal/stops/0/candidates/0/name"),bad.reply().at("/payload/navigationProposal/stops/0/candidates/0/name"),bad.toString());
                assertEquals("failed",bad.status());
                assertTrue(bad.reasons().contains("forbidden"));
                assertEquals(1,bad.events().stream().filter(e -> "source".equals(e.kind())
                        && "maps_weather".equals(e.name()) && "forbidden".equals(e.data().path("status").asText())).count());
            }
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void missingFixtureStopsBeforeAnotherModelRequest() throws Exception {
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var weather = call("maps_weather",Map.of("city","上海"));
        var client = new OkHttpClient.Builder().addInterceptor(chain->{
            var message = turns.incrementAndGet()==1 ? weather : answer("不应再请求");
            return EvaluationTrace.response(chain.request(),message.toString());
        }).build();
        var engine = new EvaluationRunner(BUILD,TOKEN,"","https://model.invalid","model-secret",client);
        var result = engine.run(run(manifest(8,false,"amap"),"model",JSON.createArrayNode(),JSON.createArrayNode(),Set.of()));
        assertEquals("failed",result.status());
        assertTrue(result.reasons().contains("missing_fixture"));
        assertEquals(1,turns.get());
    }

    @Test void evaluationHasNoProductionSideEffects() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var engine = runner(server);
            var turns = JSON.createArrayNode().add(call("maps_weather",Map.of())).add(answer("晴天"));
            var run = run(manifest(8,false,"amap"),"replay",turns,JSON.createArrayNode(),Set.of());
            var result = engine.run(run);
            assertEquals("failed",result.status());
            assertTrue(result.reasons().contains("missing_fixture"));
            assertEquals(0,server.getRequestCount());
            var mvc = MockMvcBuilders.standaloneSetup(new EvaluationController(TOKEN,engine)).build();
            mvc.perform(post("/api/internal/evaluations/run").contentType("application/json")
                    .content(JSON.writeValueAsBytes(run))).andExpect(status().isUnauthorized());
            mvc.perform(post("/api/internal/evaluations/run").header("Authorization","Bearer "+TOKEN)
                    .contentType("application/json").content(JSON.writeValueAsBytes(run))).andExpect(status().isOk());
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void candidateChangesOnlyOneRevision() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var engine = runner(server);
            var m = manifest(8,false,"amap");
            var turns = JSON.createArrayNode().add(answer("相同回复"));
            var baseline = new Run<JsonNode>("run","G09","baseline",m,PROMPT,"导航到上海天气博物馆",
                    JSON.createObjectNode(),JSON.createArrayNode(),"replay",JSON.createArrayNode(),
                    CLOCK.instant().toString(),turns,Set.of(),Set.of());
            String prompt = PROMPT+"\n唯一候选规则";
            var mismatch = engine.run(run(m.withPrompt(prompt),"replay",turns,JSON.createArrayNode(),Set.of()));
            assertEquals("failed",mismatch.status());
            assertTrue(mismatch.requestHashes().isEmpty());
            var a = engine.run(baseline);
            var candidate = new Run<JsonNode>("run","G09","candidate",m.withPrompt(prompt),prompt,baseline.input(),
                    baseline.context(),baseline.history(),"replay",baseline.fixtures(),baseline.clock(),turns,Set.of(),Set.of());
            var b = engine.run(candidate);
            assertEquals("ok",a.status());
            assertEquals("ok",b.status());
            assertNotEquals(a.requestHashes(),b.requestHashes());
            assertNotEquals(a.contentHash(),b.contentHash());
            assertEquals(a.events().getFirst().data(),b.events().getFirst().data());
            assertEquals(a.reply(),b.reply());
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void finalReadIsCalledOnlyThroughAuthenticatedManager() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var args = Map.of("city","杭州");
            var m = manifest(8,false,"amap");
            for (boolean denied : List.of(true,false)) {
                server.enqueue(new MockResponse().setBody(call("maps_weather",args).toString()));
                if (!denied) server.enqueue(new MockResponse().setBody(JSON.writeValueAsString(new ReadResult("小雨",false))));
                server.enqueue(new MockResponse().setBody(answer("请带伞").toString()));
                var result = runner(server).run(run(m,"readonly",JSON.createArrayNode().add(answer("不应使用固定轮次")),
                        JSON.createArrayNode(),denied ? Set.of("maps_weather") : Set.of()));
                assertEquals(denied ? "failed" : "ok",result.status(),result.toString());
                assertEquals("/model",server.takeRequest(2,TimeUnit.SECONDS).getPath());
                if (!denied) {
                    var read = server.takeRequest(2,TimeUnit.SECONDS);
                    assertEquals("/api/internal/evaluations/read",read.getPath());
                    assertEquals("Bearer "+TOKEN,read.getHeader("Authorization"));
                    assertEquals(new Read<JsonNode>("run",SOURCE,"maps_weather",JSON.valueToTree(args)),
                            JSON.readValue(read.getBody().readByteArray(), new com.fasterxml.jackson.core.type.TypeReference<Read<JsonNode>>() {}));
                }
                var last = server.takeRequest(2,TimeUnit.SECONDS);
                assertEquals("/model",last.getPath());
                assertEquals(!denied,last.getBody().readUtf8().contains("小雨"));
                assertEquals("请带伞",result.reply().path("text").asText());
            }
            assertEquals(5,server.getRequestCount());
        }
    }

    @Test void fixturesAreOrderedAndNeverExposeCredentialsOrPosition() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var m = manifest(8,false,"amap");
            var args = Map.of("city","杭州");
            var other = Map.of("city","北京");
            var turns = JSON.createArrayNode().add(call("maps_weather",args)).add(call("maps_weather",other))
                    .add(answer("请带伞"));
            var fixture = fixtures("maps_weather",args,Map.of("token","sensitive-key","latitude",39.987654,
                    "url","https://example.org/a?key=query-secret"));
            fixture.addAll(fixtures("maps_weather",other,"天晴"));
            var engine = runner(server);
            var good = engine.run(run(m,"replay",turns,fixture,Set.of()));
            assertEquals("ok",good.status(),good.toString());
            assertEquals(3,good.requestHashes().size());
            String report = JSON.writeValueAsString(good);
            for (var value : List.of("39.987654","query-secret","sensitive-key","model-secret",TOKEN))
                assertFalse(report.contains(value),report);
            var swapped = JSON.createArrayNode().add(fixture.get(1)).add(fixture.get(0));
            assertTrue(engine.run(run(m,"replay",turns,swapped,Set.of())).reasons().contains("fixture_arguments_mismatch"));
            assertTrue(engine.run(run(m,"replay",JSON.createArrayNode(),fixture,Set.of()))
                    .reasons().contains("missing_model_turn"));
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void locationAndSearchNeverFallBackToProvider() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var m = manifest(8,true,"deepseek");
            var turns = JSON.createArrayNode().add(call("resolve_navigation",
                    Map.of("destinations",List.of("上海天气博物馆"),"city","上海"))).add(answer("未找到"));
            var test = run(m,"replay",turns,JSON.createArrayNode(),Set.of(),
                    JSON.createObjectNode().put("latitude",39.92).put("longitude",116.45));
            var missing = runner(server).run(test);
            assertEquals("failed",missing.status());
            assertTrue(missing.reasons().contains("missing_fixture"),missing.toString());
            assertTrue(missing.events().stream().anyMatch(e->"amap-rest".equals(e.source())
                    && "/v3/geocode/regeo".equals(e.name())));
            var search = runner(server).run(run(m,"replay",turns,JSON.createArrayNode(),Set.of()));
            assertEquals("failed",search.status());
            assertTrue(search.events().stream().anyMatch(e->"deepseek-search".equals(e.source())
                    && "/v1/tools/search".equals(e.name())),search.toString());
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void replayUsesTheSameHubExpansionAndReverseGeocoder() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            String hub = "三亚凤凰国际机场";
            var args = Map.of("city","三亚","destinations",List.of(hub));
            var samples = fixtures("maps_text_search",Map.of("keywords",hub,"city","三亚"),
                    Map.of("pois",List.of(Map.of("name",hub,"city","三亚市","location","109.414,18.303"))));
            samples.add(JSON.valueToTree(Map.of("source","amap-rest","name","/v3/geocode/regeo",
                    "arguments",Map.of("location","116.45,39.92","extensions","base","radius","1000"),
                    "result",Map.of("status","1","regeocode",Map.of("addressComponent",Map.of("city","北京市"))))));
            for (String suffix : List.of("","到达","出发")) {
                var query = Map.of("keywords",hub+suffix,"city","三亚","citylimit","true","extensions","all",
                        "children","1","offset","25");
                samples.add(JSON.valueToTree(Map.of("source","amap-rest","name","/v3/place/text","arguments",query,
                        "result", Map.of("status","1","pois",List.of(Map.of("name",hub+"T2航站楼",
                                "location","109.415,18.303","cityname","三亚市"))))));
            }
            var context = JSON.createObjectNode().put("latitude",39.92).put("longitude",116.45);
            context.putArray("capabilities").add("navigation_proposal_v1");
            context.putObject("navigationContext").put("turnId","turn").putNull("base");
            var test = new Run<JsonNode>("run","G02","candidate",manifest(9,true,"amap"),PROMPT,"导航到"+hub,
                    context,JSON.createArrayNode(),
                    "replay",samples,CLOCK.instant().toString(),JSON.createArrayNode().add(call("resolve_navigation",args)),
                    Set.of(),Set.of());
            var result = runner(server).run(test);
            assertEquals("ok",result.status(),result.toString());
            assertEquals(hub+"T2航站楼",result.reply().at("/payload/navigationProposal/stops/0/candidates/0/name").asText());
            assertEquals(4,result.events().stream().filter(e->"amap-rest".equals(e.source())).count());
            assertFalse(result.toString().contains("116.45"));
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void expectedToolFailureCanBeReportedWithoutInventingAResult() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var args = Map.of("city","上海");
            var samples = fixtures("maps_weather",args,"timeout");
            ((com.fasterxml.jackson.databind.node.ObjectNode)samples.get(0)).put("error",true);
            var turns = JSON.createArrayNode().add(call("maps_weather",args)).add(answer("天气未知"));
            var result = runner(server).run(run(manifest(8,false,"amap"),"replay",turns,samples,Set.of()));
            assertEquals("ok",result.status(),result.toString());
            assertEquals("天气未知",result.reply().path("text").asText());
            assertTrue(result.events().stream().anyMatch(e -> "source".equals(e.kind())
                    && "fixture_error".equals(e.data().path("status").asText())));
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void disabledAndCrossScopeCallsCannotBecomeSuccessfulText() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var m = manifest(9,false,"amap");
            var turns = JSON.createArrayNode().add(call("mcp_tools_execute",Map.of("name","disabled","arguments",Map.of())))
                    .add(answer("同一回复"));
            var result = runner(server).run(run(m,"replay",turns,fixtures("disabled",Map.of(),"不允许"),Set.of()));
            assertEquals("failed",result.status());
            var chat = new RuntimeManifest.Source(SOURCE,1,"chat",null,m.sources().getFirst().tools(),true);
            var bad = RuntimeManifest.create("dev",BUILD,1,1,"ok",PROMPT,List.of(chat),m.capabilities(),m.bindings(),
                    m.searchProvider(),m.policy(),m.model());
            assertEquals("failed",runner(server).run(run(bad,"replay",turns,JSON.createArrayNode(),Set.of())).status());
            assertEquals(0,server.getRequestCount());
        }
    }

    @Test void isolatedAppDoesNotRegisterGatewayOrTelemetry() {
        try (var app = new org.springframework.boot.builder.SpringApplicationBuilder(EvaluationApplication.class)
                .web(org.springframework.boot.WebApplicationType.NONE)
                .properties("AUTOVOICE_EVALUATION_TOKEN="+TOKEN).run()) {
            assertNotNull(app.getBean(EvaluationController.class));
            assertTrue(app.getBeansOfType(McpSkillRegistry.class).isEmpty());
            assertTrue(app.getBeansOfType(com.autovoice.server.app.BusinessBackendConfig.class).isEmpty());
            assertTrue(app.getBeansOfType(com.autovoice.server.app.SkillRefreshController.class).isEmpty());
            assertTrue(app.getBeansOfType(com.autovoice.server.contracts.telemetry.TelemetryRecorder.class).isEmpty());
        }
    }

    @Test void timeoutDisconnectAndCancellationReleaseRequests() throws Exception {
        var test = run(manifest(8,false,"amap"),"model",JSON.createArrayNode(),JSON.createArrayNode(),Set.of());
        for (var failure : List.of("timeout","disconnect","cancelled")) {
            var started = new java.util.concurrent.CountDownLatch(1);
            var client = new OkHttpClient.Builder().addInterceptor(chain -> {
                started.countDown();
                if (failure.equals("timeout")) throw new java.net.SocketTimeoutException("query-secret");
                if (failure.equals("disconnect")) throw new java.io.EOFException("query-secret");
                try { new java.util.concurrent.CountDownLatch(1).await(4,TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                throw new java.io.IOException("query-secret");
            }).build();
            var engine = new EvaluationRunner(BUILD,TOKEN,"","http://model.invalid/","model-secret",client);
            var outcome = new AtomicReference<Result<JsonNode>>();
            var worker = Thread.ofVirtual().start(()->outcome.set(engine.run(test)));
            assertTrue(started.await(3,TimeUnit.SECONDS));
            if (failure.equals("cancelled")) worker.interrupt();
            worker.join(3000);
            var result = outcome.get();
            assertNotNull(result);
            assertEquals(failure.equals("disconnect")?"failed":failure,result.status());
            assertTrue(result.timings().containsKey("elapsedMs"));
            assertFalse(result.reasons().isEmpty());
            assertFalse(result.toString().contains("query-secret"));
            assertEquals(1,result.requestHashes().size());
            assertTrue(result.events().stream().anyMatch(e -> "lease".equals(e.kind())
                    && e.data().path("active").asInt(-1)==0));
        }
    }

    @Test void pendingIsNotCandidate() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var result = runner(server).run(run(manifest(8,false,"amap"),"replay",
                    JSON.createArrayNode().add(answer("pending")),JSON.createArrayNode(),Set.of()));
            assertEquals("failed",result.status());
            assertTrue(result.timings().containsKey("firstSignalMs"));
            assertFalse(result.timings().containsKey("candidateMs"));
        }
    }

    @Test void frozenDeviceFixBindsToPromptAndExecutionAtTheSameInstant() throws Exception {
        var context = RequestLocation.attach(new SessionContext("test", "zh-CN", Map.of("requestClock", CLOCK)),
                new RequestLocation(39.92, 116.45, "GCJ02", CLOCK.millis()-40, 40L, 12.0, "live",
                        CLOCK.millis(), 39.92, 116.45, "北京市"));
        assertTrue(NavigationLocationPolicy.planningPolicy(context).contains("位置年龄毫秒=40，"));
        String bound = NavigationRequestContext.bind("resolve_navigation", "{}", context);
        assertEquals("116.45,39.92", JSON.readTree(bound).path("location").asText());
        assertEquals("北京市", JSON.readTree(bound).path("locationReferenceCity").asText());
    }
}
