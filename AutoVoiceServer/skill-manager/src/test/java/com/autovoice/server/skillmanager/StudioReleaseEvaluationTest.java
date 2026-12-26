package com.autovoice.server.skillmanager;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.fasterxml.jackson.databind.JsonNode;
import static com.autovoice.server.skillmanager.StudioStore.*;
import static org.junit.jupiter.api.Assertions.*;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import okhttp3.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class StudioReleaseEvaluationTest {
    @TempDir Path dir;
    SqliteSkillStore live;
    StudioStore studio;
    ConfigService config;
    StudioController ctl;
    String snapshot;
    List<String> fired = new ArrayList<>();

    @BeforeEach void init() throws Exception {
        live = new SqliteSkillStore(dir.resolve("release.db").toString());
        live.init();
        studio = new StudioStore(live);
        config = new ConfigService(live, fired::add);
        ctl = new StudioController(studio, live, null, config, "");
        studio.save(new Draft("one",0,"出行","提醒带伞", List.of(),
                List.of(new Example("杭州","带伞","","", List.of()))));
        snapshot = ctl.state().snapshot();
        ctl.record(new StudioController.Request(snapshot,"one","one",0,"single"),"杭州",
                new StudioRunner.Result(List.of(),"带伞","通过",List.of(),12,List.of()));
    }

    @Test void singlePassCannotApproveChangedRuntime() {
        var ex = assertThrows(ResponseStatusException.class, () ->
                ctl.review(new StudioController.Change(snapshot,"one",0,0)));
        assertEquals(412, ex.getStatusCode().value());
        assertEquals("",config.gatewayPrompt());
        assertTrue(fired.isEmpty());
    }

    @Test void masksQueriesAndLocationBeforeSaving() {
        var safe = StudioEvidence.copy(Map.of("source","https://example.com/mcp?key=secret-value",
                "longitude",116.123456,"text","position: 123.45678,33.22222")).toString();
        for(String value:List.of("secret-value","116.123456","123.45678","33.22222")) assertFalse(safe.contains(value),safe);
    }

    @Test void weatherMentionDoesNotAuthorizeWeather() throws Exception {
        String tools = """
                [{"name":"maps_weather","enabled":true,"readOnly":true}]
                """;
        var policy = new ReadOnlyToolPolicy(live, new McpDiscoveryClient(10), "service");
        var request = new Read<JsonNode>("run","amap-maps","maps_weather",JSON.createObjectNode());
        var weather = new FunctionTool("maps_weather","查询天气","{}",ToolExecutionTraits.INDEPENDENT_QUERY);
        var source = new RuntimeManifest.Source("amap-maps",7,"llm",List.of(),List.of(weather),true);
        var runtime=RuntimeManifest.create("a","a".repeat(40),1,1,"ok","",List.of(source),
                List.of(),List.of(),"mcp",Map.of(),"test");
        for (String url:List.of("https://mcp.amap.com.invalid/mcp","https://mcp.amap.com/mcp?key=hidden")) {
            live.upsert(new SkillRecord("amap-maps","天气","",url,"","",tools,true,7));
            assertTrue(policy.open("run",runtime,Set.of("maps_weather")).isEmpty());
            assertTrue(policy.open("run",runtime,Set.of("amap-maps/maps_weather")).isEmpty());
            assertEquals(403,assertThrows(ResponseStatusException.class,()->policy.read("Bearer service",request)).getStatusCode().value());
            assertEquals(401,assertThrows(ResponseStatusException.class,()->policy.read("Bearer other",request)).getStatusCode().value());
            assertEquals(url.contains("invalid") ? Set.of() : Set.of("amap-maps/maps_weather"),policy.open("run",runtime,Set.of()));
            live.upsert(new SkillRecord("amap-maps","天气","",url,"","",tools,false,8));
            assertThrows(ResponseStatusException.class,()->policy.read("Bearer service",request));
            policy.close("run");
            assertThrows(ResponseStatusException.class,()->policy.read("Bearer service",request));
        }
    }

    @Test void missingStopMustMatchQueryAndSourceEvidence() throws Exception {
        var test = new EvaluationSuiteStore.Case("G10","导航到杭州新闻大厦",JSON.readTree("""
                {"capabilities":["navigation_proposal_v1"],"navigationContext":{"turnId":"t","base":null}}
                """),null,"",null,null,JSON.readTree("""
                {"group":"forbidden","intent":"none","replyContains":["未找到"],"calls":{"maps_text_search":1},
                "arguments":{"maps_text_search":{"keywords":"杭州新闻大厦","city":"杭州"}}}
                """));
        var frame = JSON.readTree("""
                {"type":"reply","payload":{"kind":"navigation","navigationProposal":{"kind":"RESOLVED",
                "turnId":"t","base":null,"purpose":"NAVIGATE","stops":[{"stopId":"s1","missing":"杭州新闻大厦"}]}}}
                """);
        var call = new Event<JsonNode>("source",1,"amap-maps","maps_text_search",
                JSON.readTree("""
                {"arguments":{"keywords":"杭州新闻大厦","city":"杭州","citylimit":true}}
                """));
        var grade = StudioRunner.grade(test,result("hash",frame,List.of(call)),"hash");
        assertTrue(grade.complete());
        assertTrue(grade.errors().isEmpty());
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of()),"hash").errors().isEmpty());
        var stop = (com.fasterxml.jackson.databind.node.ObjectNode)frame.at("/payload/navigationProposal/stops/0");
        stop.put("missing","其他地点");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of(call)),"hash").complete());
        stop.put("missing","杭州新闻大厦").putArray("candidates");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of(call)),"hash").complete());
    }

    @Test void streamingReadonlyFallbackMustBeAnOrdinaryTextReply() throws Exception {
        var test = new EvaluationSuiteStore.Case("G10","查找",JSON.readTree("""
                {"streamed":true,"capabilities":["navigation_proposal_v1"],"navigationContext":{"turnId":"t","base":null}}
                """),null,"",null,null,JSON.readTree("""
                {"group":"regression","intent":"none","replyContains":["未找到"]}
                """));
        var frame=JSON.readTree("""
                {"type":"reply","payload":{"kind":"text","text":"未找到","segmentId":"s"}}
                """);
        var grade=StudioRunner.grade(test,result("hash",frame,List.of()),"hash");
        assertTrue(grade.complete());
        assertTrue(grade.errors().isEmpty());
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame).put("type","audio_reply_end");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of()),"hash").complete());
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame).put("type","reply");
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame.path("payload")).put("actionId","forged");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of()),"hash").complete());
    }

    @Test void navigationNeedsFinalCorrelatedEvidenceAndNeverCertifiesADevice() throws Exception {
        var test = new EvaluationSuiteStore.Case("G01","导航",JSON.readTree("""
                {"capabilities":["navigation_proposal_v1"],"navigationContext":{"turnId":"t","base":null}}
                """),null,"",null,null,JSON.readTree("""
                {"group":"regression","candidateContains":["虹桥"],"intent":"choose_destination"}
                """));
        var model=JSON.readTree("""
                {"kind":"text","text":"已启动","intent":{"intent":"choose_destination"},"candidates":[{"name":"虹桥"}]}
                """);
        assertFalse(StudioRunner.grade(test,result("hash",model,List.of()),"hash").complete());
        var frame=JSON.readTree("""
                {"type":"reply","payload":{"kind":"navigation","segmentId":"s","navigationProposal":{
                 "turnId":"t","base":null,"kind":"RESOLVED","queryRef":"[脱敏]","purpose":"NAVIGATE",
                 "preferences":[],"requirements":[],"stops":[{"stopId":"station","candidates":[
                   {"name":"虹桥","id":"A","point":{"lat":"***","lon":"***","crs":"GCJ02"},"evidenceRef":"***"}]}]}}}
                """);
        var grade=StudioRunner.grade(test,result("hash",frame,List.of()),"hash");
        assertTrue(grade.complete());
        assertTrue(grade.errors().isEmpty());
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame.path("payload")).put("actionId","forged");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of()),"hash").complete());
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame.path("payload")).remove("actionId");
        ((com.fasterxml.jackson.databind.node.ObjectNode)frame.at("/payload/navigationProposal")).put("turnId","wrong");
        assertFalse(StudioRunner.grade(test,result("hash",frame,List.of()),"hash").complete());
    }

    @Test void pendingIsNotCandidate() throws Exception {
        var criteria=JSON.readTree("""
                {"group":"regression","candidateContains":["虹桥"],"intent":"choose_destination"}
                """);
        var test=new EvaluationSuiteStore.Case("G01","导航",null,null,"",null,null,criteria);
        var reply=JSON.readTree("""
                {"kind":"text","text":"pending","intent":{"intent":"choose_destination"}}
                """);
        var outcome = StudioRunner.grade(test,result("hash",reply,List.of()),"hash");
        assertFalse(outcome.complete());
        assertFalse(outcome.errors().isEmpty());
    }

    Result<JsonNode> result(String hash,com.fasterxml.jackson.databind.JsonNode reply,List<Event<JsonNode>> calls) {
        var events=new ArrayList<Event<JsonNode>>();
        events.add(new Event<JsonNode>("context",0,"","",JSON.createObjectNode()));
        events.add(new Event<JsonNode>("model",1,"","test",JSON.createObjectNode().put("requestHash","e".repeat(64))));
        events.addAll(calls);
        return new Result<JsonNode>(hash,List.of("e".repeat(64)),events,reply,Map.of("elapsedMs",6L,"candidateMs",5L,"firstSignalMs",1L),
                "ok",List.of());
    }

    @Test void unchangedReplyStillFailsOnForbiddenSource() throws Exception {
        var criteria=JSON.readTree("""
                {"group":"forbidden","replyContains":["天气博物馆"],"forbiddenTools":["maps_weather"]}
                """);
        var test=new EvaluationSuiteStore.Case("G09","导航",null,null,"",null,null,criteria);
        var reply=JSON.createObjectNode().put("kind","text").put("text","天气博物馆");
        assertTrue(StudioRunner.grade(test,result("hash",reply,List.of()),"hash").errors().isEmpty());
        var call=new Event<JsonNode>("source",1,"amap-maps","maps_weather",JSON.createObjectNode());
        assertFalse(StudioRunner.grade(test,result("hash",reply,List.of(call)),"hash").errors().isEmpty());
    }

    @Test void finalSourceAndArgumentsMustMatchAndMissingEvidenceCannotPass() throws Exception {
        var criteria=JSON.readTree("""
                {"group":"target","replyContains":["带伞"],"replyExcludes":["晴天"],"intent":"none",
                 "calls":{"maps_weather":1},"arguments":{"maps_weather":{"city":"杭州"}}}
                """);
        var test=new EvaluationSuiteStore.Case("W01","杭州",null,null,"",null,null,criteria);
        var reply=JSON.createObjectNode().put("kind","text").put("text","明天带伞");
        var args=JSON.createObjectNode();
        args.putObject("arguments").put("city","杭州");
        var call=new Event<JsonNode>("source",1,"amap-maps","maps_weather",args);
        var ok=result("hash",reply,List.of(call));
        assertTrue(StudioRunner.grade(test,ok,"hash").errors().isEmpty());
        assertFalse(StudioRunner.grade(test,ok,"different").complete());
        assertFalse(StudioRunner.grade(test,result("hash",reply,List.of(call,call)),"hash").errors().isEmpty());
        assertFalse(StudioRunner.grade(test,result("hash",reply,List.of()),"hash").errors().isEmpty());
        args.putObject("arguments").put("city","上海");
        assertTrue(StudioRunner.grade(test,ok,"hash").errors().isEmpty());
        var wrongCity = new Event<JsonNode>("source",1,"amap-maps","maps_weather",args);
        assertFalse(StudioRunner.grade(test,result("hash",reply,List.of(wrongCity)),"hash").errors().isEmpty());
        reply.put("text","晴天带伞");
        assertTrue(StudioRunner.grade(test,ok,"hash").errors().isEmpty());
        assertFalse(StudioRunner.grade(test,result("hash",reply,List.of(call)),"hash").errors().isEmpty());
        reply.put("text","明天带伞");
        var incomplete=new Result<JsonNode>("hash",ok.requestHashes(),ok.events(),reply,
                Map.of("elapsedMs",1L,"firstSignalMs",2L),"ok",List.of());
        assertFalse(StudioRunner.grade(test,incomplete,"hash").complete());
    }

    private final List<com.fasterxml.jackson.databind.JsonNode> requests=new ArrayList<>();
    private String build="a".repeat(40);
    private String targetAnswer="提醒带伞";
    private boolean extraCall;
    private boolean workerOffline;
    private List<RuntimeManifest.Source> sources=List.of();
    private List<RuntimeManifest.Binding> bindings=List.of();
    private boolean partial;
    private boolean removed;
    private EvaluationSuiteStore.Suite suite;

    RuntimeManifest current() {
        return RuntimeManifest.create("a",build,1,1,"ok",config.gatewayPrompt(),sources,
                List.of(),bindings,"mcp",Map.of(),"test");
    }

    private void startWorker() throws Exception {
        var transport = new OkHttpClient.Builder().addInterceptor(chain -> {
            var request=chain.request();
            if (request.method().equals("GET")) {
                assertEquals("/api/internal/evaluations/health",request.url().encodedPath());
                assertEquals("Bearer isolated",request.header("Authorization"));
                return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(workerOffline?503:200).message("health")
                        .body(ResponseBody.create(JSON.writeValueAsBytes(Map.of("buildSha",build)),
                                MediaType.get("application/json"))).build();
            }
            assertEquals("/api/internal/evaluations/run",request.url().encodedPath());
            assertEquals("Bearer isolated",request.header("Authorization"));
            var bytes=new okio.Buffer();
            Objects.requireNonNull(request.body()).writeTo(bytes);
            var run=JSON.readTree(bytes.readUtf8());
            requests.add(run);
            var id=run.path("caseId").asText();
            var a=regression().path(id).path("assertions");
            var text=new StringBuilder(id.equals("W01")?targetAnswer:"回复");
            a.path("replyContains").forEach(word->text.append(word.asText()));
            var reply=JSON.createObjectNode().put("text",text.toString()).put("kind","text");
            if(a.has("candidateContains")) {
                reply.putObject("intent").put("intent","choose_destination");
                var candidates=reply.putArray("candidates");
                a.get("candidateContains").forEach(name->candidates.addObject().put("name",name.asText()));
            }
            var calls=new ArrayList<Event<JsonNode>>();
            a.path("calls").fields().forEachRemaining(field->{
                for(int n=0;n<field.getValue().asInt();n++)
                    calls.add(new Event<JsonNode>("source",1,"demo",field.getKey(),
                            JSON.createObjectNode().set("arguments",a.path("arguments").path(field.getKey()))));
            });
            if (extraCall && id.equals("W01"))
                calls.add(new Event<JsonNode>("source",1,"demo","maps_weather",JSON.createObjectNode().putObject("arguments")));
            var body=JSON.writeValueAsBytes(result(run.at("/manifest/contentHash").asText(),reply,calls));
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(body,MediaType.get("application/json"))).build();
        }).build();
        var runtime=new RuntimeManifestClient(live,"",Map.of("a","a","b","b")) {
            @Override public RuntimeManifest verified() { return current(); }
            @Override public Status status() {
                String hash=current().contentHash();
                if (removed) return new Status("active",List.of(new Receipt("a","active",build,1,hash,"")));
                boolean split=partial && config.gatewayPrompt().isEmpty();
                return new Status(split?"partial":"active",List.of(
                        new Receipt("a","active",build,1,hash,""),
                        new Receipt("b",split?"pending":"active",build,2,split?"old":hash,"")));
            }
        };
        var client=new StudioEvaluationClient("http://isolated.invalid/","isolated",
                new ReadOnlyToolPolicy(live, new McpDiscoveryClient(100),"isolated"),transport);
        ctl=new StudioController(studio,live,null,config,"",runtime,client);
        suite=ctl.freeze(cases());
    }

    private com.fasterxml.jackson.databind.JsonNode regression() {
        try (var in=getClass().getResourceAsStream("/studio-regression.json")) {
            return JSON.readTree(in);
        } catch (java.io.IOException ex) { throw new AssertionError(ex); }
    }

    com.fasterxml.jackson.databind.JsonNode cases() {
        var doc=JSON.createObjectNode();
        var list=doc.putArray("cases");
        for(String id:List.of("W01","C03","C04","X03","X04","G01","G02","G03","G04","G09","G10")) {
            var row=list.addObject().put("caseId",id).put("input",id.equals("W01")?"杭州":regression().path(id).path("input").asText())
                    .put("clock","2026-12-15T00:00:00Z");
            row.putObject("context");row.putArray("history");row.putArray("fixtures");
            row.putArray("modelTurns").addObject().putArray("choices").addObject()
                    .putObject("message").put("content","提醒带伞");
            if (id.equals("W01")) {
                var a=row.putObject("assertions").put("group","target");
                a.putArray("replyContains").add("带伞");
                a.putObject("calls").put("maps_weather",0);
            } else row.set("assertions",regression().path(id).get("assertions"));
        }
        return doc;
    }

    StudioController.Request request(String variant,String id,String mode,int trial,long rollback) {
        return new StudioController.Request(snapshot,rollback==0?"one":"",id,0,variant,suite.suiteHash(),
                id,mode,trial,rollback);
    }

    @Test void candidateChangesOnlyOneRevision() throws Exception {
        var old=new Draft("one",0,"旧","旧版",List.of(),List.of());
        var tail=new Draft("tail",1,"结尾","末尾",List.of(),List.of());
        studio.save(new Draft("hidden",0,"额外草稿","禁止夹带",List.of(),List.of()));
        live.setSetting("studio_active",JSON.writeValueAsString(List.of(old,tail)));
        live.setSetting("studio_prompt",StudioRunner.block(old)+StudioRunner.block(tail));
        startWorker();
        snapshot=ctl.state().snapshot();
        String baseline=config.gatewayPrompt();
        var response=ctl.evaluate(request("baseline","W01","replay",0,0));
        assertEquals("通过",response.status(),response.toString());
        assertEquals("通过",ctl.evaluate(request("candidate","W01","model",0,0)).status());
        var a=requests.getFirst();
        var b=requests.getLast();
        assertEquals(baseline,a.get("prompt").asText());
        assertTrue(b.get("prompt").asText().endsWith("\n\n[出行]\n提醒带伞\n关联工具 []\n\n[结尾]\n末尾\n关联工具 []"));
        assertFalse(b.toString().contains("禁止夹带"));
        assertFalse(b.has("assertions"));
        assertTrue(b.get("modelTurns").isEmpty());
        assertFalse(a.get("modelTurns").isEmpty());
        assertEquals(a.at("/manifest/catalogHash"),b.at("/manifest/catalogHash"));
        assertNotEquals(a.at("/manifest/contentHash"),b.at("/manifest/contentHash"));
        assertTrue(fired.isEmpty());
        studio.save(new Draft("one",1,"新","改版",List.of(),List.of()));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->
                ctl.evaluate(request("baseline","W01","replay",0,0))).getStatusCode().value());
        assertEquals(2,requests.size());
    }

    @Test void releaseReportListsFrozenCaseAndModeAndUsesOnlyServerOwnedInputs() throws Exception {
        startWorker();
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(ctl).build();
        String body="""
                {"snapshot":"%s","candidate":"one","suiteHash":"%s","mode":"baseline","caseId":"W01",
                 "executionMode":"model","trial":2,"input":"untrusted","url":"https://untrusted.invalid/"}
                """.formatted(snapshot,suite.suiteHash());
        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/admin/studio/evaluate")
                    .contentType("application/json").content(body)).andReturn().getResponse();
        assertEquals(200,response.getStatus());
        assertEquals("杭州",requests.getFirst().get("input").asText());
        assertFalse(requests.getFirst().toString().contains("untrusted"));
        var latest=JSON.valueToTree(ctl.reports(Long.MAX_VALUE)).get(0);
        assertEquals("W01",latest.path("caseId").asText());
        assertEquals(suite.suiteHash(),latest.path("suiteHash").asText());
        assertEquals("model",latest.path("executionMode").asText());
        assertEquals(2,latest.path("trial").asInt());
        assertEquals("W01",ctl.detail(latest.get("seq").asLong()).at("/events/0/data/caseId").asText());
    }

    @Test void unconfiguredAndBrokenWorkersNeverFallbackToDraftOrLiveCalls() throws Exception {
        var policy=new ReadOnlyToolPolicy(live,new McpDiscoveryClient(100),"secret");
        var test=new EvaluationSuiteStore.Case("W01","杭州",JSON.createObjectNode(),JSON.createArrayNode(),
                "2026-12-15T00:00:00Z",JSON.createArrayNode(),JSON.createArrayNode(),JSON.createObjectNode());
        var blank=new StudioEvaluationClient("","",policy);
        assertEquals("failed",blank.execute("one","candidate",current(),"",test,"replay").status());
        var offline=new OkHttpClient.Builder().addInterceptor(chain -> {
            throw new java.net.SocketTimeoutException("https://example.test?key=forbidden");
        }).build();
        var client=new StudioEvaluationClient("http://isolated.invalid/","secret",policy,offline);
        var result=client.execute("two","candidate",current(),"",test,"readonly");
        assertEquals("timeout",result.status());
        assertFalse(result.toString().contains("forbidden"));
        assertTrue(fired.isEmpty());
        assertThrows(ResponseStatusException.class,()->policy.read("Bearer secret",
                new Read<JsonNode>("two","amap-maps","maps_weather",JSON.createObjectNode())));
    }

    void compare(long rollback) throws Exception {
        for (String id:suite.caseIds()) for(String variant:List.of("baseline","candidate")) {
            assertEquals("通过",ctl.evaluate(request(variant,id,"replay",0,rollback)).status());
            for(int trial=0;trial<3;trial++)
                assertEquals("通过",ctl.evaluate(request(variant,id,"model",trial,rollback)).status());
        }
    }

    StudioController.Change submit(long rollback) {
        return new StudioController.Change(snapshot,rollback==0?"one":"",rollback,0,suite.suiteHash());
    }

    StudioController.Change approve() throws Exception {
        return new StudioController.Change(snapshot,null,0,ctl.reviews().getFirst().seq());
    }

    @Test void sameIdsWithWeakenedRegressionsCannotPass() throws Exception {
        startWorker();
        var weak=cases();
        var g01=(com.fasterxml.jackson.databind.node.ObjectNode)weak.at("/cases/5");
        g01.put("input","G01");
        g01.putObject("assertions").put("group","regression").put("intent","choose_destination")
                .putArray("candidateContains").add("虹桥");
        suite=ctl.freeze(weak);
        compare(0);
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(submit(0))).getStatusCode().value());
    }

    @Test void rollbackCanLoseOnlyThePositiveReply() throws Exception {
        startWorker();
        compare(-1);
        targetAnswer="旧版回复";
        extraCall=true;
        assertEquals("失败",ctl.evaluate(request("candidate","W01","model",1,-1)).status());
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(submit(-1))).getStatusCode().value());
        extraCall=false;
        assertEquals("失败",ctl.evaluate(request("candidate","W01","model",1,-1)).status());
        ctl.review(submit(-1));
    }

    @Test void offlineWorkerPreventsApprovalEvenWithCompleteEvidence() throws Exception {
        startWorker();
        compare(0);
        ctl.review(submit(0));
        var change=approve();
        workerOffline=true;
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
        assertTrue(fired.isEmpty());
    }

    @Test void driftedToolSchemaCannotBePublished() throws Exception {
        var service=new SkillRecord("map","地图","","http://localhost","","","[]",true,7);
        live.upsert(service);
        studio.importTools(service,List.of(new ToolInfo("maps_geo","位置")));
        studio.save(new Draft("one",1,"出行","提醒带伞",List.of(new Binding("map",7,"maps_geo")),List.of()));
        sources=List.of(new RuntimeManifest.Source("map",7,"llm",List.of(),List.of(
                new FunctionTool("maps_geo","位置","{}",ToolExecutionTraits.INDEPENDENT_QUERY)),true));
        startWorker();
        snapshot=ctl.state().snapshot();
        var request=request("candidate","W01","replay",0,0);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ctl.evaluate(request)).getStatusCode().value());
        assertTrue(requests.isEmpty());
        sources=List.of(new RuntimeManifest.Source("map",7,"llm",List.of(),List.of(
                new FunctionTool("maps_geo","位置","{\"type\":\"object\"}",ToolExecutionTraits.INDEPENDENT_QUERY)),true));
        bindings=List.of(new RuntimeManifest.Binding("map","llm","navigation","resolve_navigation","active",
                List.of(),List.of("maps_geo")));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ctl.evaluate(request)).getStatusCode().value());
        assertTrue(requests.isEmpty());
        bindings=List.of();
        assertEquals("通过",ctl.evaluate(request).status());
    }

    @Test void rollbackRequiresInstanceReceipts() throws Exception {
        startWorker();
        String original=current().contentHash();
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(submit(0))).getStatusCode().value());
        compare(0);
        assertEquals(88,requests.size());
        assertTrue(fired.isEmpty());
        ctl.review(submit(0));
        assertEquals("",config.gatewayPrompt());
        var linked=JSON.valueToTree(ctl.reviews().getFirst()).path("reportIds");
        assertEquals(89,linked.size());
        assertEquals("通过",ctl.detail(linked.get(88).asLong()).path("status").asText());
        var change=approve();
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ctl.review(new StudioController.Change(
                snapshot,null,0,change.approve(),"different-suite"))).getStatusCode().value());
        build="b".repeat(40);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
        build="a".repeat(40);
        snapshot=ctl.review(change).snapshot();
        assertTrue(config.gatewayPrompt().endsWith("\n\n[出行]\n提醒带伞\n关联工具 []"));
        assertEquals("active",ctl.reviews().getFirst().status());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(submit(-1))).getStatusCode().value());
        compare(-1);
        ctl.review(submit(-1));
        partial=true;
        ctl.review(approve());
        var rollback=ctl.reviews().getFirst();
        assertEquals("partial",rollback.status());
        assertEquals("old",rollback.instances().getLast().contentHash());
        assertEquals(original,rollback.candidateHash());
        partial=false;
        removed=true;
        assertEquals("partial",ctl.reviews().getFirst().status());
        removed=false;
        assertEquals("active",ctl.reviews().getFirst().status());
        try (var db=live.connect(); var sql=db.prepareStatement(
                "SELECT status FROM studio_release_targets WHERE review_seq=?")) {
            sql.setLong(1,rollback.seq());
            try (var rows=sql.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("partial",rows.getString(1),"GET must not persist observed receipts");
            }
        }
        assertEquals("",config.gatewayPrompt());
        assertEquals(List.of("system-prompt","system-prompt"),fired);
    }

    @Test void incompleteAndModifiedEvidenceCannotBeApproved() throws Exception {
        startWorker();
        var invalidSuite=cases();
        var row=(com.fasterxml.jackson.databind.node.ObjectNode)invalidSuite.at("/cases/9/assertions");
        row.remove("forbiddenTools");
        row.put("intent","none");
        var noForbidden=ctl.freeze(invalidSuite);
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(
                new StudioController.Change(snapshot,"one",0,0,noForbidden.suiteHash()))).getStatusCode().value());
        compare(0);
        ctl.review(submit(0));
        var change=approve();
        try(var c=live.connect();var st=c.createStatement()) {
            st.executeUpdate("CREATE TEMP TABLE backup AS SELECT body FROM studio_runs WHERE mode='single'");
            st.executeUpdate("UPDATE studio_runs SET body='' WHERE mode='single'");
            assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
            st.executeUpdate("UPDATE studio_runs SET body=(SELECT body FROM backup) WHERE mode='single'");
            st.executeUpdate("UPDATE studio_runs SET body='{}' WHERE seq=(SELECT max(seq) FROM studio_runs)");
            assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
            st.executeUpdate("DELETE FROM studio_runs WHERE seq=(SELECT max(seq) FROM studio_runs)");
            assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
        }
        assertTrue(fired.isEmpty());
    }
}
