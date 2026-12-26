package com.autovoice.server.app;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.navigationcap.*;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SkillRuntimeControllerTest {
    @Test void vehicleIdIsRejectedBeforeAnyRemoteConnection() {
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() {
                return List.of(new SkillConfig("builtin-vehicle", "remote", "", "llm", "https://example.test/mcp",
                        "", "", "[]", true, 1, List.of()));
            }
            @Override public PlatformConfig fetchPlatformConfig() { return PlatformConfig.disabled(); }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c,t) -> fail("unexpected MCP connection"), List.of())) {
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertEquals(0, registry.runtimeState().version());
        }
    }

    @Test void vehicleReceiptPreservesManifestAndRejectsCrossRangeGrant() throws Exception {
        var config = new java.util.concurrent.atomic.AtomicReference<PlatformConfig>();
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(); }
            @Override public PlatformConfig fetchPlatformConfig() { return config.get(); }
        };
        var navigation = new NavigationCapability(null, NavigationSearchPolicy.DEFAULT);
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c,t) -> fail("unexpected MCP connection"), List.of(navigation))) {
            var controller = new SkillRuntimeController(registry, "secret", "gateway", "b".repeat(64),
                    "amap", NavigationSearchPolicy.DEFAULT);
            var request = new MockHttpServletRequest();
            request.addHeader(SkillPlatformClient.SERVICE_TOKEN_HEADER, "secret");
            assertEquals(401, controller.revocations(new MockHttpServletRequest()).getStatusCode().value());
            assertEquals(Map.of(), controller.revocations(request).getBody());
            var baseline = controller.get(request).getBody();
            var mapper = new ObjectMapper();
            String installedHash = "";
            for (String range : List.of("car_control", "weather")) {
                int seq = range.equals("car_control") ? 1 : 2;
                var refs = List.of(new RuntimeManifest.SkillTool("builtin-vehicle", "car_control", 1));
                var skill = new RuntimeManifest.Skill("windows", 1, range, "车窗", "控制车窗", refs, false,
                        new SkillRouter.RoutingSpec(List.of("车窗"), List.of(), false));
                var candidate = RuntimeManifest.create("manager", baseline.buildSha(), 1, 1, "ok", "business", "chat",
                        List.of(DeviceActionCatalog.vehicleSource()), List.of(), List.of(skill),
                        List.of(new RuntimeManifest.SkillRoute(range, skill.id(), 1)),
                        List.of(new RuntimeManifest.SkillGrant(skill.id(), range, refs)),
                        List.of(navigation.descriptor()), List.of(), "amap", baseline.policy(), baseline.model(), seq, "v" + seq);
                var payload = new PlatformConfig(candidate.releaseId(), seq, candidate.contentHash(), "",
                        List.of(installedHash), "business", "chat", candidate.sources(), candidate.chatSources(),
                        candidate.skills(), candidate.routes(), candidate.grants(), List.of(),
                        Map.of(refs.getFirst().key(), 1L), Map.of("builtin-vehicle", 1L));
                config.set(mapper.readValue(mapper.writeValueAsBytes(payload), PlatformConfig.class));
                registry.refresh();
                var receipt = controller.get(request).getBody();
                if (seq == 1) {
                    assertEquals("ok", receipt.lastRefreshStatus());
                    assertEquals(candidate.sources(), receipt.sources());
                    assertEquals(candidate.contentHash(), receipt.contentHash());
                    installedHash = candidate.contentHash();
                } else {
                    assertEquals("rejected", receipt.lastRefreshStatus());
                    assertEquals(installedHash, receipt.contentHash());
                    assertEquals(1, receipt.releaseSeq());
                }
            }
        }
    }

    @Test void readWhileRefreshIsStagedSeesOnlyPublishedRevisions() throws Exception {
        var revision=new java.util.concurrent.atomic.AtomicInteger(1);
        var loading=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var client=new SkillPlatformClient("","") {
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
                new ChatSystemPromptStore(),60000,5000,(c,t)->McpToolSession.replay(c,Map.of(),(n,a)->fail(n)),List.of());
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
        var client = new SkillPlatformClient("","") {
            @Override public List<SkillConfig> fetchEnabled() { return configs; }
            @Override public String fetchSystemPrompt() {return "private-prompt";}
            @Override public String fetchChatSystemPrompt() {return "chat";}
        };
        var tools=Map.of("maps_geo",new FunctionTool("maps_geo","","{}"),
                "maps_text_search",new FunctionTool("maps_text_search","","{}"));
        boolean[] offline={false};
        try (var registry=new McpSkillRegistry(client,new DirectToolInjector(),new SystemPromptStore(),
                new ChatSystemPromptStore(),60000,5000,(c,t)->{
                    if (offline[0]) throw new IllegalStateException("unreachable");
                    return McpToolSession.replay(c,tools,(n,a)->fail(n));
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
