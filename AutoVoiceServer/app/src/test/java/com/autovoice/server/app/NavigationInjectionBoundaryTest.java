package com.autovoice.server.app;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;

import com.autovoice.server.businesscatalog.NavigationTurns;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class NavigationInjectionBoundaryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RESOLVE = "resolve_navigation";
    private static final String WRAP = "mcp_tools_execute";
    private static final String ARGS = "{\"destinations\":[\"北京南站\"],\"city\":\"北京\",\"location\":\"1,1\"}";
    private static final String POI = "{\"pois\":[{\"name\":\"北京南站\",\"city\":\"北京市\",\"location\":\"116.3785,39.8652\"}]}";

    private record Observed(Reply reply, List<String> tools, String prompt, int queries, int rounds) {}

    private static MockResponse response(String name) throws Exception {
        var body = JSON.createObjectNode();
        var msg = body.putArray("choices").addObject().putObject("message");
        if (name != null && name.startsWith("text:")) msg.put("content", name.substring(5));
        else if (name == null) msg.put("content", "unexpected model continuation");
        else {
            String args = switch (name) {
                case "navigate" -> "{\"poiname\":\"北京南站\",\"lat\":39.86,\"lon\":116.38}";
                case WRAP -> "{\"name\":\"resolve_navigation\",\"arguments\":" + ARGS + "}";
                default -> ARGS;
            };
            msg.putArray("tool_calls").addObject().put("id", name).put("type","function")
                    .putObject("function").put("name",name).put("arguments",args);
        }
        return new MockResponse().setHeader("Content-Type","application/json").setBody(body.toString());
    }

    private Observed exercise(int count, String... calls) throws Exception {
        var client = new OkHttpClient();
        var cfg = new SkillConfig("custom", "fixture", "", "llm", "https://fixture.invalid",
                "", "", "[]", true, 1, List.of("navigation"));
        var platform = new SkillPlatformClient("","") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(cfg); }
            @Override public String fetchSystemPrompt() { return "test"; }
            @Override public String fetchChatSystemPrompt() { return ""; }
        };
        var tools = new LinkedHashMap<String,FunctionTool>();
        var names = new ArrayList<>(List.of("maps_geo", "maps_text_search"));
        for (int i=1; i<count; i++) names.add("other_"+i);
        for (String name : names) tools.put(name,new FunctionTool(name,name,
                "{\"type\":\"object\",\"properties\":{\"keywords\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"}}}",
                ToolExecutionTraits.INDEPENDENT_QUERY));
        var session = McpToolSession.replay(cfg, tools, (name, args) -> fail("unexpected remote call"));
        var queries = new AtomicInteger();
        var navigation = new NavigationCapability((gate,name,args,maps)->{
            queries.incrementAndGet();
            return POI;
        }, NavigationSearchPolicy.DEFAULT);
        try (var server = new MockWebServer();
             var reg = new McpSkillRegistry(platform, all->ToolInjectors.forCount(all.size()).inject(all),
                     new SystemPromptStore(),new ChatSystemPromptStore(),60000,5000,
                     (c,t)->session, List.of(navigation))) {
            reg.refresh();
            server.start();
            for (String name : calls) server.enqueue(response(name));
            server.enqueue(response(null));
            var provider = reg.requestTools("llm",DeepSeekLlmProvider.defaultTools(),"");
            try (var model = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(client),"test",server.url("/").toString(),
                    (id,event)->{},provider,5000,null,()->"")) {
                var service = new NavigationTurnService(true, reg, null, java.time.Clock.systemUTC());
                var ctx = new SessionContext("test","zh",Map.of(
                        NavigationTurns.CONNECTION, new NavigationTurns.Connection("test", "epoch", service),
                        NavigationTurns.INPUT, new NavigationTurns.Input("t1", null, null)));
                var reply = service.complete(ctx, "导航到北京南站", "u1", model).get(10,TimeUnit.SECONDS);
                JsonNode first = JSON.readTree(Objects.requireNonNull(server.takeRequest(2,TimeUnit.SECONDS)).getBody().readUtf8());
                var visible = new ArrayList<String>();
                first.path("tools").forEach(t -> visible.add(t.at("/function/name").asText()));
                return new Observed(reply,visible,first.at("/messages/0/content").asText(),queries.get(),server.getRequestCount());
            }
        }
    }

    @ParameterizedTest @ValueSource(ints={8,9,10})
    void resolverStaysVisible(int count) throws Exception {
        var result = exercise(count);
        assertEquals(1,Collections.frequency(result.tools(),RESOLVE));
        assertFalse(result.tools().contains("navigate"));
        assertTrue(result.prompt().contains(RESOLVE));
        assertEquals(count>8,result.tools().contains(WRAP));
        assertEquals(count>8,result.tools().contains("mcp_tools_get"));
        assertFalse(result.tools().contains("maps_geo"));
    }

    private void candidate(Observed result, int rounds) {
        assertEquals(1,result.queries());
        assertEquals(rounds,result.rounds());
        assertNull(result.reply().intent());
        assertNotNull(result.reply().navigation(), result.reply().speakText());
        assertTrue(result.reply().navigation().stops().toString().contains("北京南站"));
    }

    @ParameterizedTest @ValueSource(ints={8,9,10})
    void directResolutionTerminates(int count) throws Exception { candidate(exercise(count,RESOLVE),1); }

    @ParameterizedTest @ValueSource(ints={8,9,10})
    void directNavigateCannotCommit(int count) throws Exception {
        var rejected = exercise(count,"navigate",RESOLVE);
        assertNull(rejected.reply().intent());
        assertNull(rejected.reply().navigation());
        assertEquals(0,rejected.queries());
        assertEquals(1,rejected.rounds());
    }

    @ParameterizedTest @ValueSource(ints={9,10})
    void wrappedResolutionTerminates(int count) throws Exception { candidate(exercise(count,WRAP),1); }

    @ParameterizedTest @ValueSource(ints={8, 9, 10})
    void aModelCannotClaimNavigationStarted(int count) throws Exception {
        for (String claim : List.of("导航已经开始，祝您旅途愉快", "导航启动成功", "导航开始了", "已开启导航", "开始导航了")) {
            var result = exercise(count, "text:" + claim);
            assertNull(result.reply().navigation());
            assertNull(result.reply().intent());
            assertEquals(0, result.queries());
            assertEquals("没有可确认的候选地点，请重新说出目的地。", result.reply().speakText(), claim);
        }
    }

    @ParameterizedTest @ValueSource(ints={8, 9, 10})
    void aModelCanAskAboutNavigation(int count) throws Exception {
        var result = exercise(count, "text:是否开始导航？");
        assertEquals("是否开始导航？", result.reply().speakText());
        assertEquals(0, result.queries());
        assertNull(result.reply().navigation());
    }
}
