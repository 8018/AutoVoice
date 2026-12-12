package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.FunctionTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class DeepSeekGeocodeRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Test void sameConfiguredRestGeocoderServesDirectSelectorAndActualFacade() throws Exception {
        var calls = new AtomicInteger();
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path,args) -> {
            calls.incrementAndGet();
            return JSON.readTree("{\"status\":\"1\",\"geocodes\":[{\"formatted_address\":\"北京市丰台区北京西站\",\"city\":\"北京市\",\"district\":\"丰台区\",\"level\":\"兴趣点\",\"location\":\"116.321,39.895\"}]}");
        });
        try (var registry=registry(planner)) {
            registry.refresh();
            String args="{\"address\":\"北京西站\",\"city\":\"北京\"}";
            assertEquals("兴趣点",JSON.readTree(registry.callTool("maps_geo",args)).path("geocodes").get(0).path("level").asText());
            registry.callTool("mcp_tools_execute","{\"name\":\"maps_geo\",\"arguments\":"+args+"}");
            var result=JSON.readTree(registry.callTool("resolve_navigation","{\"destinations\":[\"北京西站\"],\"city\":\"北京\"}"));
            assertEquals(1,result.path("destinations").get(0).path("candidates").size());
            assertEquals(3,calls.get());
        }
    }
    @Test void restFailureDoesNotFallBackToIdentityStrippingMcp() {
        var planner = new AmapRoutePreview(Clock.systemUTC(), (path,args) -> {throw new java.io.IOException("private detail");});
        try (var registry=registry(planner)) {
            registry.refresh();
            var error=assertThrows(McpToolException.class,()->registry.callTool("maps_geo","{\"address\":\"北京西站\"}"));
            assertEquals("AMap geocode unavailable",error.getMessage());
            assertNull(error.getCause());
        }
    }
    private static McpSkillRegistry registry(AmapRoutePreview planner) {
        var config=new SkillConfig("amap-maps","地图","导航","http://localhost/unused","","","",true,1L);
        var platform=new SkillPlatformClient(new OkHttpClient(),"","") {
            @Override public List<SkillConfig> fetchEnabled(){return List.of(config);}
            @Override public String fetchSystemPrompt(){return null;}
            @Override public String fetchChatSystemPrompt(){return null;}
        };
        String schema="{\"type\":\"object\",\"properties\":{\"address\":{\"type\":\"string\"},\"city\":{\"type\":\"string\"},\"keywords\":{\"type\":\"string\"}}}";
        var geo=new FunctionTool("maps_geo","",schema,com.autovoice.server.contracts.ToolExecutionTraits.INDEPENDENT_QUERY);
        var search=new FunctionTool("maps_text_search","",schema,com.autovoice.server.contracts.ToolExecutionTraits.INDEPENDENT_QUERY);
        // A null MCP transport guarantees that a wrong fallback cannot masquerade as a pass.
        var session=new McpToolSession(config,null,Map.of(geo.name(),geo,search.name(),search));
        return new McpSkillRegistry(platform,new DirectToolInjector(),new SystemPromptStore(),new ChatSystemPromptStore(),60000,5000,
                (c,t)->session,(name,args,maps)->"{\"pois\":[{\"name\":\"北京西站\",\"address\":\"莲花池东路118号\",\"city\":\"北京市\"}]}",c->planner);
    }
}
