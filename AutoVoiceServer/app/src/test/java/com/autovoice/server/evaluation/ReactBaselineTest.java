package com.autovoice.server.evaluation;

import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.contracts.tools.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.*;
import com.autovoice.server.skillmcp.SkillRoutingPolicy;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.*;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** B01. The scripted draft deliberately repeats an unsupported claim for the missing-day control. */
class ReactBaselineTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String BUILD = "b".repeat(64), PROMPT = "车载助手", F0 = "2026-12-15T02:00:00Z";
    static final String D = "get_current_datetime", W = "maps_weather";
    static final List<String> DOUBLE = List.of("今天几号，杭州明天会下雨吗","今天几号杭州明天会下雨吗","今天几号？杭州明天会下雨吗？");
    static final String IF = "明天星期几，如果是周三，再查杭州那天会不会下雨";
    static final String RAIN = "杭州明天会下雨吗";
    static final List<String> PROTECTED = List.of("翻译‘查天气再播新闻’","今天几号，不用查天气",
            "今天的新闻里提到天气预警了吗","导航到上海天气博物馆");

    static RuntimeManifest catalog() {
        var read = new ToolExecutionTraits(true,true,false);
        var weather = new FunctionTool(W, "查询天气", """
                {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}
                """,read);
        var date = new FunctionTool(D, "查询日期", """
                {"type":"object","properties":{"timezone":{"type":"string"},"offsetDays":{"type":"integer"}}}
                """,read);
        var sources = List.of(new RuntimeManifest.Source("weather-src",1,"llm",List.of(),List.of(weather),true),
                new RuntimeManifest.Source("datetime-src",1,"llm",List.of(),List.of(date),true));
        var skills = List.of(
                new RuntimeManifest.Skill("umbrella",1,"weather","天气","按城市查天气",
                        List.of(new RuntimeManifest.SkillTool("weather-src",W,1)),false),
                new RuntimeManifest.Skill("calendar",1,"datetime","日期","查日期",
                        List.of(new RuntimeManifest.SkillTool("datetime-src",D,1)),false));
        var routes = skills.stream().map(s -> new RuntimeManifest.SkillRoute(s.range(),s.id(),1)).toList();
        var grants = skills.stream().map(s -> new RuntimeManifest.SkillGrant(s.id(),s.range(),s.bindings())).toList();
        var policy = NavigationSearchPolicy.DEFAULT;
        return RuntimeManifest.create("offline",BUILD,1,1,"ok",PROMPT,"",sources,List.of(),skills,routes,grants,
                List.of(new NavigationCapability(null,policy).descriptor()),List.of(),"amap",
                JSON.convertValue(policy,new TypeReference<>(){}),DeepSeekLlmProvider.MODEL,1,"rel-1");
    }

    static JsonNode weather(boolean missing) throws Exception {
        var result = JSON.readTree(ReactBaselineTest.class.getResource("/umbrella-cases.json"))
                .at("/cases/0/fixtures/0/result");
        if (missing) ((ArrayNode)result.path("forecasts")).remove(1);
        return result;
    }

    static Object fixture(String name, Object arguments, Object result) {
        return Map.of("source",name.equals(W)?"weather-src":"datetime-src","name",name,
                "arguments",arguments,"result",result);
    }

    static Object call(String id, String name, Object args) throws Exception {
        return Map.of("id",id,"type","function","function",Map.of("name",name,"arguments",JSON.writeValueAsString(args)));
    }

    static Object message(Object... calls) {
        var message = calls[0] instanceof String ? Map.of("role","assistant","content",calls[0])
                : Map.of("role","assistant","tool_calls",List.of(calls));
        return Map.of("choices",List.of(Map.of("message",message)));
    }

    static Run<JsonNode> script(String input, String clock, List<?> fixtures, Object... turns) {
        return new Run<>("fixed","replay","candidate",catalog(),PROMPT,input,JSON.createObjectNode(),
                JSON.createArrayNode(),"replay",JSON.valueToTree(fixtures),clock,JSON.valueToTree(turns),Set.of(),Set.of());
    }

    static List<Event<JsonNode>> events(Result<JsonNode> result, String kind) {
        return result.events().stream().filter(e -> kind.equals(e.kind())).toList();
    }

    static List<String> trace(Result<JsonNode> result) {
        assertEquals("ok",result.status(),result::toString);
        assertEquals(0,events(result,"lease").getFirst().data().path("active").asInt(-1));
        return result.events().stream().filter(e -> Set.of("model","source","feedback").contains(e.kind()))
                .map(e -> e.kind()+"/"+e.name()+"/"+e.data().path("tools")+e.data().path("arguments")
                        +e.data().path("status")+e.data().path("id")).toList();
    }

    @Test void routeWithAndWithoutPunctuation() {
        var context = SkillRouter.Context.EMPTY;
        assertEquals(List.of(SkillRouter.Kind.CLARIFY,SkillRouter.Kind.NONE,SkillRouter.Kind.NONE),
                DOUBLE.stream().map(s -> SkillRoutingPolicy.route(s,context).kind()).toList());
        assertEquals("weather",SkillRoutingPolicy.route(RAIN,context).range());
        assertEquals("datetime",SkillRoutingPolicy.route("今天几号",context).range());
    }

    @Test void managedControlsAreRepeatable() throws Exception {
        var runner = new EvaluationRunner(BUILD,"offline","","","",new OkHttpClient());
        var controls = new LinkedHashMap<String,Run<JsonNode>>();
        for (var text : DOUBLE) controls.put("A01-"+controls.size(),script(text,F0,List.of(),message("请分开问")));
        controls.put("A02",script(IF,F0,List.of(),message("请分开问")));
        for (var text : PROTECTED) controls.put("A09-"+controls.size(),script(text,F0,List.of(),message("未查天气")));
        controls.put("A15-chat",script("你好",F0,List.of(),message("你好")));
        controls.put("A15-command",script("打开车窗",F0,List.of(),message("收到")));
        var city = Map.of("city","杭州");
        for (boolean missing : List.of(false,true)) {
            controls.put(missing?"A04-known-unsupported-draft":"A04-normal",script(RAIN,F0,
                    List.of(fixture(W,city,weather(missing))),message(call("w",W,city)),message("杭州明天有小雨")));
        }
        for (var entry : controls.entrySet()) {
            var first = runner.run(entry.getValue());
            var second = runner.run(entry.getValue());
            assertEquals(trace(first),trace(second));
            assertEquals(first.reply(),second.reply());
            boolean single = entry.getKey().startsWith("A04");
            assertEquals(single?List.of(W):List.of(),events(first,"source").stream().map(Event::name).toList());
            var firstTools = events(first,"model").getFirst().data().path("tools");
            if (single) {
                assertEquals(JSON.valueToTree(List.of(W)), firstTools);
                assertEquals(2,first.requestHashes().size());
            } else if (entry.getKey().startsWith("A01") || entry.getKey().equals("A02")) {
                assertTrue(firstTools.isEmpty());
            }
            System.out.println("P0 " + entry.getKey()+" "+trace(first)+" "+first.reply().path("text"));
        }
    }
}
