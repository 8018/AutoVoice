package com.autovoice.server.evaluation;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Replay the same suite imported into Studio. Synthetic catalog and turns cannot establish live model quality. */
class UmbrellaReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BUILD = "b".repeat(64);
    private static final String PROMPT = "车载助手";
    private static final String RULE = "\n\n[出门带伞建议]\n按目的地和日期查询天气一次，遇雨提醒带伞。"
            + "缺少城市先追问，查询失败说明未知。\n关联工具 [maps_weather]";
    private static final ToolExecutionTraits READ = new ToolExecutionTraits(true,true,false);
    private static final Set<String> IDS = Set.of("W01","W03","W07","G01","G02","G03","G04",
            "G09","G10","C03","C04","X03","X04");

    private static RuntimeManifest catalog() throws Exception {
        var schema = JSON.readTree(UmbrellaReplayTest.class.getResource("/navigation-facade-golden.json")).at("/schemas/0");
        var maps = new ArrayList<FunctionTool>();
        schema.forEach(t -> maps.add(new FunctionTool(t.path("name").asText(),"",t.path("parametersJson").asText(),READ)));
        maps.add(new FunctionTool("maps_weather","按城市查询天气预报","""
                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                """,READ));
        var news = new FunctionTool("web_search","检索新闻或公开网页","""
                {"type":"object","additionalProperties":false,"required":["mode"],"properties":{
                 "mode":{"type":"string","enum":["web","news","local","city","international"]},
                 "city":{"type":"string"},"query":{"type":"string"},"today":{"type":"boolean"}}}
                """,READ);
        var time = new FunctionTool("get_current_datetime","查询指定时区的日期和时间","""
                {"type":"object","properties":{"timezone":{"type":"string"},"offsetDays":{"type":"integer"}}}
                """,READ);
        var sources = List.of(
                new RuntimeManifest.Source("amap-maps",1,"llm",null,maps,true,List.of(NavigationCapability.ROUTE_PREVIEW)),
                new RuntimeManifest.Source("builtin-datetime",2,"llm",null,List.of(time),true),
                new RuntimeManifest.Source("builtin-web-search",3,"llm",null,List.of(news),true));
        var policy = NavigationSearchPolicy.DEFAULT;
        return RuntimeManifest.create("offline",BUILD,1,1,"ok",PROMPT,sources,
                List.of(new NavigationCapability(null,policy).descriptor()),
                List.of(new RuntimeManifest.Binding("amap-maps","llm","navigation","resolve_navigation","active",List.of(),
                        List.of("maps_geo","maps_around_search","maps_text_search","maps_search_detail","maps_regeocode"))),
                "amap",JSON.convertValue(policy,new TypeReference<>(){}),DeepSeekLlmProvider.MODEL);
    }

    @TestFactory List<DynamicTest> umbrellaFixedSuite() throws Exception {
        var url = getClass().getResource("/umbrella-cases.json");
        assertNotNull(url,"Missing umbrella replay suite");
        var rows = JSON.readTree(url).path("cases");
        Set<String> actual = new HashSet<>();
        var tests = new ArrayList<DynamicTest>();
        var baseline = catalog();
        for (var row : rows) {
            String id = row.path("caseId").asText();
            assertTrue(actual.add(id),"Duplicate "+id);
            tests.add(DynamicTest.dynamicTest(id,()->replay(baseline,row,id)));
        }
        assertEquals(IDS,actual);
        return tests;
    }

    private static void replay(RuntimeManifest baseline, JsonNode row, String id) {
        var calls = new AtomicInteger();
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            calls.incrementAndGet();
            throw new java.io.IOException("external call");
        }).build();
        var engine = new EvaluationRunner(BUILD,"offline","https://manager.invalid","https://model.invalid","",client);
        var assertions = row.path("assertions");
        var forbidden = new HashSet<String>();
        assertions.path("forbiddenTools").forEach(tool->forbidden.add(tool.asText()));
        for (String variant : List.of("baseline","candidate")) {
            String prompt = variant.equals("baseline") ? PROMPT : PROMPT+RULE;
            var manifest = baseline.withPrompt(prompt);
            var context = (com.fasterxml.jackson.databind.node.ObjectNode)row.path("context").deepCopy();
            if (id.startsWith("G")) {
                context.putArray("capabilities").add("navigation_proposal_v1");
                context.putObject("navigationContext").put("turnId","turn").putNull("base");
            }
            var request = new Run<JsonNode>("offline-"+id+"-"+variant,id,variant,manifest,prompt,
                    row.path("input").asText(),context,row.path("history"),"replay",row.path("fixtures"),
                    row.path("clock").asText(),row.path("modelTurns"),forbidden,Set.of());
            var result = engine.run(request);
            assertEquals("ok",result.status(),result.toString());
            assertEquals(manifest.contentHash(),result.contentHash());
            assertEquals(row.path("modelTurns").size(),result.requestHashes().size());
            assertEquals(0,calls.get());
            assertTrue(result.events().stream().noneMatch(e->forbidden.contains(e.name())));
            var sources = result.events().stream().filter(e->"source".equals(e.kind())).toList();
            var choices = result.reply().at("/payload/navigationProposal/stops/0/candidates");
            var text = (id.startsWith("G") ? result.reply().path("payload") : result.reply()).path("text").asText("");
            if (id.startsWith("G")) assertFalse(result.reply().path("payload").has("intent"));
            else assertEquals(assertions.path("intent").asText(),result.reply().at("/intent/intent").asText("none"));
            // A missing stop is represented on the wire; wording is owned by the device.
            if (id.equals("G10")) assertEquals("杭州新闻大厦",
                    result.reply().at("/payload/navigationProposal/stops/0/missing").asText());
            else for (var expected : assertions.path("replyContains")) assertTrue(text.contains(expected.asText()),text);
            for (var excluded : assertions.path("replyExcludes")) assertFalse(text.contains(excluded.asText()),text);
            for (var expected : assertions.path("candidateContains"))
                assertTrue(choices.toString().contains(expected.asText()),choices.toString());
            switch (id) {
                case "W01","W07" -> {
                    assertEquals(1,sources.size());
                    assertEquals("maps_weather",sources.getFirst().name());
                    assertEquals("W01".equals(id)?"杭州":"上海",sources.getFirst().data().at("/arguments/city").asText());
                    assertEquals("W01".equals(id)?"ok":"fixture_error",sources.getFirst().data().path("status").asText());
                }
                case "W03","C03","C04","X04" -> assertTrue(result.events().stream().noneMatch(
                        e->"call".equals(e.kind()) || "source".equals(e.kind())));
                case "G01","G02","G03","G04","G09" -> {
                    assertTrue(result.timings().containsKey("candidateMs"));
                    if ("G03".equals(id)) {
                        assertEquals(2,choices.size());
                        choices.forEach(c->assertTrue(c.path("name").asText().startsWith("星巴克(北京")));
                    }
                    if ("G04".equals(id)) {
                        assertTrue(sources.stream().anyMatch(e->"maps_text_search".equals(e.name())
                                && "北京南站".equals(e.data().at("/arguments/keywords").asText())));
                        assertTrue(sources.stream().anyMatch(e->"maps_around_search".equals(e.name())));
                    }
                }
                case "G10" -> {
                    assertTrue(choices.isMissingNode());
                    assertEquals("杭州新闻大厦",sources.getFirst().data().at("/arguments/keywords").asText());
                }
                case "X03" -> {
                    assertEquals(1,sources.size());
                    var e = sources.getFirst();
                    assertEquals("builtin-web-search",e.source());
                    assertEquals("web_search",e.name());
                    assertEquals(JSON.valueToTree(Map.of("today",true,"mode","news","query","天气预警")),
                            e.data().path("arguments"));
                }
                default -> fail("Unrecognized case "+id);
            }
        }
    }
}
