package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.StudioStore.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.*;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class StudioTest {
    @TempDir Path dir;
    SqliteSkillStore live;
    StudioStore studio;
    Tool tool = new Tool("source",7,new ToolInfo("lookup","查询"));
    Draft draft = new Draft("one",0,"查找","按关键字查询",List.of(new Binding("source",7,"lookup")),List.of());

    @BeforeEach void init() throws Exception {
        live = new SqliteSkillStore(dir.resolve("studio.db").toString());
        live.init();
        studio = new StudioStore(live);
    }

    @Test void importsOnlySelectedToolsAndGuardsDraftRevisions() throws Exception {
        var source = new SkillRecord("source","源","","url","","",
                "[{\"name\":\"lookup\",\"enabled\":true}]",true,7);
        live.upsert(source);
        studio.importTools(source,List.of(tool.spec(),new ToolInfo("private","")));
        assertEquals(List.of(tool),studio.read(false).tools());
        var saved=studio.save(draft);
        assertEquals(1,saved.revision());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->studio.save(draft)).getStatusCode().value());
        studio.save(saved);
        assertEquals(2,new StudioStore(live).read(false).drafts().getFirst().revision());
        assertEquals(List.of(source),live.findAll(false));
        studio.importTools(source,List.of(tool.spec()));
        assertEquals(List.of(tool),studio.read(false).tools());
        studio.importTools(source,List.of(new ToolInfo("lookup","新版查询")));
        assertThrows(ResponseStatusException.class,()->resolve(List.of(saved),studio.read(false).tools()));
        live.delete("source");
        assertThrows(ResponseStatusException.class,()->studio.save(saved));
    }

    @Test void builtinSearchDiscoveryOmitsServiceCredentialAndKeepsExternalReferencesBlocked() throws Exception {
        String url = "http://127.0.0.1:8093/mcp/web-search";
        var discovery = org.mockito.Mockito.mock(McpDiscoveryClient.class);
        var controller = new StudioController(studio,live,discovery,new ConfigService(live,id->{}),"");
        var search = new ToolInfo("web_search","搜索");
        org.mockito.Mockito.when(discovery.discover(url,"","")).thenReturn(List.of(search));
        for (String id : List.of("builtin-web-search","other")) {
            live.upsert(new SkillRecord(id,"搜索","",url,"X-Skill-Token","env:SKILL_SERVICE_TOKEN","[]",true,9));
        }
        assertEquals(search,controller.scan("builtin-web-search").state().tools().getFirst().spec());
        assertEquals(422,assertThrows(ResponseStatusException.class,()->controller.scan("other")).getStatusCode().value());
        org.mockito.Mockito.verify(discovery).discover(url,"","");
        org.mockito.Mockito.verifyNoMoreInteractions(discovery);
    }

    @Test void reusesSharedBindingAndRejectsDifferentSourcesWithTheSameName() {
        var second = new Draft("two",1,"另一个","其他规则",draft.bindings(),List.of());
        assertEquals(List.of(tool),resolve(List.of(draft,second),List.of(tool)));
        var conflict = new Draft("three",1,"冲突","其他规则",List.of(new Binding("other",7,"lookup")),List.of());
        assertThrows(ResponseStatusException.class,()->resolve(List.of(draft,conflict),
                List.of(tool,new Tool("other",7,tool.spec()))));
    }

    @Test void actualRequestMatchesEvidenceAndOnlySecondRoundContainsFixture() throws Exception {
        try (var model=new MockWebServer()) {
            model.enqueue(new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","reasoning_content":"private",
                "tool_calls":[{"id":"abc","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}
                """));
            model.enqueue(new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"查到了"}}]}
                """));
            model.start();
            var runner = new StudioRunner("test-secret",model.url("/chat").toString());
            var example = new Example("查找","查到了","lookup","",
                    List.of(new Fixture("lookup",JSON.createObjectNode(),JSON.readTree("{\"value\":719}"))));
            var result=runner.evaluate("系统",List.of(draft),List.of(tool),example);
            assertEquals("通过",result.status(),result.toString());
            assertEquals(List.of(1,2),result.timings().stream().filter(t->"model".equals(t.phase()))
                    .map(StudioRunner.Timing::round).toList());
            assertTrue(result.timings().stream().anyMatch(t->"tool".equals(t.phase()) && t.round()==1
                    && "lookup".equals(t.tool()) && "ok".equals(t.outcome())));
            assertTrue(result.timings().stream().allMatch(t->t.durationMs()>=0 && t.durationMs()<=result.elapsedMs()));
            var sent=result.events().stream().filter(e->e.kind().equals("实发 Prompt")).toList();
            assertEquals(2,sent.size());
            var first=JSON.readTree(model.takeRequest().getBody().readUtf8());
            var second=JSON.readTree(model.takeRequest().getBody().readUtf8());
            assertEquals(first,sent.getFirst().data());
            assertEquals(second,sent.getLast().data());
            assertTrue(first.toString().contains(draft.instructions()));
            assertFalse(first.toString().contains("719"));
            assertTrue(second.toString().contains("719"));
            assertFalse(result.toString().contains("test-secret"));
            assertFalse(result.toString().contains("private"));
            assertTrue(result.events().stream().filter(e -> e.kind().equals("调度参数"))
                    .anyMatch(e -> e.data().toString().contains("abc")));
        }
    }

    @Test void masksNestedArgumentsWithoutEditingTheSource() {
        var raw=Map.of("arguments","{\"api_key\":\"sensitive\"}","content","Bearer secret-value");
        var safe=StudioEvidence.copy(raw).toString();
        assertFalse(safe.contains("sensitive"));
        assertFalse(safe.contains("secret-value"));
        assertTrue(raw.get("arguments").contains("sensitive"));
    }

    @Test void reviewsAreVersionBoundAndReversible() throws Exception {
        var fired=new ArrayList<String>();
        var config=new ConfigService(live,fired::add);
        var ctl=new StudioController(studio,live,null,config,"");
        var d=studio.save(new Draft("test",0,"业务","规则",List.of(),
                List.of(new Example("问题","答案","","",List.of()))));
        var snapshot=ctl.state().snapshot();
        var change=new StudioController.Change(snapshot,"test",0,0);
        assertEquals(412,assertThrows(ResponseStatusException.class,()->ctl.review(change)).getStatusCode().value());
        ctl.record(new StudioController.Request(snapshot,"test","test",0,"single"),"问题",
                new StudioRunner.Result(List.of(),"答案","通过",List.of(),24,List.of()));
        assertEquals("答案",ctl.detail(ctl.reports(Long.MAX_VALUE).getFirst().seq()).get("reply").asText());
        ctl.review(change);
        assertEquals("",config.gatewayPrompt());
        var approve=new StudioController.Change(snapshot,null,0,ctl.reviews().getFirst().seq());
        ctl.review(approve);
        assertEquals("",config.getSystemPrompt());
        assertTrue(config.gatewayPrompt().endsWith(StudioRunner.block(d)));
        assertThrows(ResponseStatusException.class,()->ctl.review(approve));
        var next=ctl.state().snapshot();
        ctl.review(new StudioController.Change(next,null,-1,0));
        ctl.review(new StudioController.Change(next,null,0,ctl.reviews().getFirst().seq()));
        assertEquals("",config.gatewayPrompt());
        assertEquals(List.of("system-prompt","system-prompt"),fired);
    }

    @Test void deviceSpansDoNotMixWallTimeAndMonotonicTime() throws Exception {
        try(var c=live.connect(); var st=c.createStatement()){
            st.execute("CREATE TABLE rounds(utterance_id TEXT,start_ms INTEGER)");
            st.execute("CREATE TABLE events(id INTEGER PRIMARY KEY,utterance_id TEXT,stage TEXT,payload_json TEXT)");
            st.execute("INSERT INTO rounds VALUES('a',999),('b',321)");
            st.execute("""
                    INSERT INTO events VALUES
                    (1,'a','utterance_start','{"source":"recording_start","deviceElapsedMs":500}'),
                    (2,'a','vad_end','{"deviceElapsedMs":700}'),
                    (3,'a','candidates_drawn','{"deviceElapsedMs":950}'),
                    (4,'a','candidate_tapped','{"deviceElapsedMs":1950}'),
                    (5,'a','map_launch_accepted','{"deviceElapsedMs":1970}'),
                    (6,'b','utterance_start','{"source":"explicit_text"}')
                    """);
        }
        var dev=new DeviceRounds(dir.resolve("studio.db").toString());
        var a=dev.rounds("").getFirst();
        assertEquals(250L,a.spans().get("candidates_drawn"));
        assertEquals(1000L,a.spans().get("user_wait"));
        assertEquals(20L,a.spans().get("tap_to_launch"));
        assertTrue(dev.rounds("b").getFirst().spans().isEmpty());
    }

    @Test void forbiddenLiveToolNeverLeavesTheRunner() throws Exception {
        try(var model=new MockWebServer()){
            model.enqueue(new MockResponse().setBody("""
                    {"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"blocked","type":"function",
                    "function":{"name":"lookup","arguments":"{}"}}]}}]}
                    """));
            model.enqueue(new MockResponse().setBody("""
                    {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                    """));
            model.start();
            var runner=new StudioRunner("test",model.url("/chat").toString());
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            var r=runner.evaluate("system",List.of(draft),List.of(tool),
                    new Example("test","ok","","lookup",List.of()),(t,args)->{
                        calls.incrementAndGet();
                        return new McpDiscoveryClient.ReadResult("unexpected",false);
                    });
            assertEquals(0,calls.get());
            assertTrue(r.events().stream().anyMatch(e->e.kind().contains("禁调拦截")));
            assertNotEquals("通过",r.status());
        }
    }
}
