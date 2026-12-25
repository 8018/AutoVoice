package com.autovoice.server.app;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.navigationcap.*;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillRuntimeControllerTest {
    @Test void readWhileRefreshIsStagedSeesOnlyPublishedRevisions() throws Exception {
        var revision=new java.util.concurrent.atomic.AtomicInteger(1);
        var loading=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var client=new SkillPlatformClient(new OkHttpClient(),"","") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(new SkillConfig("svc","test","","llm","https://test.invalid",
                        "","","[]",true,revision.get(),List.of()));
            }
            @Override public String fetchSystemPrompt() {
                if (revision.get()==2) {
                    loading.countDown();
                    try { assertTrue(resume.await(5,java.util.concurrent.TimeUnit.SECONDS)); }
                    catch(InterruptedException ex) { throw new AssertionError(ex); }
                }
                return "prompt"+revision.get();
            }
            @Override public String fetchChatSystemPrompt() {return "chat";}
        };
        try(var registry=new McpSkillRegistry(client,new DirectToolInjector(),new SystemPromptStore(),
                new ChatSystemPromptStore(),60000,5000,(c,t)->mock(McpToolSession.class),List.of());
            var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var controller=new SkillRuntimeController(registry,"secret","a","a".repeat(40),
                    "amap",NavigationSearchPolicy.DEFAULT);
            var request=new MockHttpServletRequest();
            request.addHeader("X-Skill-Service-Token","secret");
            registry.refresh();
            revision.set(2);
            var next=executor.submit(registry::refresh);
            try {
                assertTrue(loading.await(5,java.util.concurrent.TimeUnit.SECONDS));
                var old=controller.get(request).getBody();
                assertEquals(1,old.sources().getFirst().revision());
                assertTrue(old.validHashes("prompt1"));
            } finally { resume.countDown(); }
            next.get(5,java.util.concurrent.TimeUnit.SECONDS);
            var latest=controller.get(request).getBody();
            assertEquals(2,latest.sources().getFirst().revision());
            assertTrue(latest.validHashes("prompt2"));
        }
    }

    @Test void refreshReportsPublishedState() throws Exception {
        var cfg = new SkillConfig("map","test","","llm","https://mcp.amap.com/mcp?key=test-secret",
                "X-Key","private-value","[]",true,2,List.of("navigation"));
        var configs = new ArrayList<>(List.of(cfg));
        var client = new SkillPlatformClient(new OkHttpClient(),"","") {
            @Override public List<SkillConfig> fetchEnabled() { return configs; }
            @Override public String fetchSystemPrompt() {return "private-prompt";}
            @Override public String fetchChatSystemPrompt() {return "chat";}
        };
        var session=mock(McpToolSession.class);
        when(session.tools()).thenReturn(Map.of("maps_geo",new FunctionTool("maps_geo","","{}"),
                "maps_text_search",new FunctionTool("maps_text_search","","{}")));
        boolean[] offline={false};
        try (var registry=new McpSkillRegistry(client,new DirectToolInjector(),new SystemPromptStore(),
                new ChatSystemPromptStore(),60000,5000,(c,t)->{
                    if (offline[0]) throw new IllegalStateException("unreachable");
                    return session;
                },List.of(new NavigationCapability(null,NavigationSearchPolicy.DEFAULT)))) {
            var controller=new SkillRuntimeController(registry,"test-token","one","a".repeat(40),
                    "amap",NavigationSearchPolicy.DEFAULT);
            var request=new MockHttpServletRequest();
            assertEquals(401,controller.get(request).getStatusCode().value());
            request.addHeader("X-Skill-Service-Token","test-token");
            assertEquals(0,controller.get(request).getBody().snapshotVersion());
            registry.refresh();
            RuntimeManifest first=controller.get(request).getBody();
            assertTrue(first.validHashes("private-prompt"));
            assertEquals("active",first.bindings().getFirst().status());
            assertEquals(java.util.List.of("navigation.route-preview"),first.sources().getFirst().features());
            String raw=new ObjectMapper().writeValueAsString(first);
            assertTrue(new ObjectMapper().readTree(raw).at("/bindings/0/internalTools").toString().contains("maps_geo"));
            for (String secret : List.of("test-secret","private-value","private-prompt","mcp.amap.com"))
                assertFalse(raw.contains(secret));
            configs.add(cfg);
            registry.refresh();
            var rejected=controller.get(request).getBody();
            assertEquals("rejected",rejected.lastRefreshStatus());
            assertEquals(first.contentHash(),rejected.contentHash());
            assertEquals(first.snapshotVersion(),rejected.snapshotVersion());
            configs.removeLast();
            offline[0]=true;
            registry.refresh();
            var degraded=controller.get(request).getBody();
            assertEquals("degraded",degraded.lastRefreshStatus());
            assertEquals("missing_tools",degraded.bindings().getFirst().status());
            assertFalse(degraded.sources().getFirst().connected());
            assertEquals(2,degraded.snapshotVersion());
        }
    }
}
