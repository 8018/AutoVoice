package com.autovoice.server.app;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.TtsProvider;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;

import com.autovoice.server.businesscatalog.BusinessTurn;

import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.businesscatalog.speech.RealtimeChatProvider;
import com.autovoice.server.contracts.tools.FunctionTool.ToolCapability;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.gateway.GatewayCodec;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NavigationTurnAssemblyTest {
    @org.junit.jupiter.api.Test void revokeWhileNavigationWorkerWaitsForSdk() throws Exception {
        var waiting = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var cancel = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        StageGate gate = new StageGate() {
            public boolean tryStart() { return true; }
            public AutoCloseable onCancel(Runnable action) {
                cancel.set(action);
                return () -> cancel.compareAndSet(action, null);
            }
        };
        try (var runtime = new com.autovoice.server.agentloop.AgentExecutionRuntime()) {
            var result = NavigationTurnService.submitRead(runtime, gate, () -> {
                waiting.countDown();
                try { return new CountDownLatch(1).await(8, TimeUnit.SECONDS); }
                catch (InterruptedException error) { interrupted.countDown(); throw error; }
            });
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            cancel.get().run();
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            assertThrows(CancellationException.class, () -> result.get(2, TimeUnit.SECONDS));
            assertNull(cancel.get());
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CAPABILITY = "navigation_proposal_v1";

    @org.junit.jupiter.api.Test
    void revokedTurnCannotPublishLateNavigationSnapshot() throws Exception {
        var reads = new AtomicInteger();
        try (var registry = source(reads)) {
            var service = new NavigationTurnService(true,registry,null,java.time.Clock.systemUTC());
            var ctx = new SessionContext("s","zh-CN",Map.of(
                    NavigationTurns.CONNECTION, new NavigationTurns.Connection("s","epoch",service),
                    NavigationTurns.INPUT, new NavigationTurns.Input("old",null,null)));
            var pending = new CompletableFuture<Reply>();
            var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
            var result = service.complete(ctx,"导航去上海天气博物馆","old",(text, context) -> {
                var snapshot = registry.currentSnapshot();
                var binding = snapshot.capability(com.autovoice.server.navigationcap.NavigationCapability.Bound.class)
                        .orElseThrow();
                ToolCapability.Invocation.from(context).execute(binding,snapshot.version(),
                        """
                        {"city":"上海","destinations":["上海天气博物馆"]}
                        """,ToolCallTrace.NONE);
                return pending;
            },valid::get);
            assertEquals(1,reads.get());
            valid.set(false);
            pending.complete(Reply.ofText("late"));
            assertInstanceOf(StageGate.Revoked.class,assertThrows(CompletionException.class,result::join).getCause());
            var field = NavigationTurnService.class.getDeclaredField("snapshots");
            field.setAccessible(true);
            assertEquals(0, ((NavigationSnapshotStore<?>) field.get(service)).size());
        }
    }

    @org.junit.jupiter.api.Test
    void displayedEditAnswersDoNotTriggerAnotherModelOrPlaceLookup() {
        var service = new NavigationTurnService(true, null, null, java.time.Clock.systemUTC());
        var snapshot = BusinessTurn.parse(Map.of("turnId", "edit", "history", List.of(), "focus", "navigation",
                "domains", Map.of("navigation", Map.of("status", "ACTIVE", "expectation", "DETAILS"))), "edit");
        var context = new SessionContext("s", "zh-CN", Map.of(
                NavigationTurns.CONNECTION, new NavigationTurns.Connection("s", "epoch", service),
                NavigationTurns.INPUT, new NavigationTurns.Input("edit", null, null),
                BusinessTurn.FIELD, snapshot, BusinessTurn.EDIT, true));
        for (var answer : List.of("选第二个", "不对，是第一个", "确认修改", "取消修改")) {
            var result = service.complete(context, answer, "edit", (text, ctx) -> {
                throw new AssertionError("unexpected model call");
            }).join();
            assertNull(result.navigation());
            assertNull(result.intent());
        }
    }

    @org.junit.jupiter.api.Test
    void missingStopAnswerWaitsForTargetedRefineWithoutCallingTheModel() {
        var service = new NavigationTurnService(true,null,null,java.time.Clock.systemUTC());
        var context = new SessionContext("session","zh-CN",Map.of(
                NavigationTurns.CONNECTION, new NavigationTurns.Connection("session","epoch",service),
                NavigationTurns.INPUT, new NavigationTurns.Input("fill",
                        new Reply.NavigationBase("trip",1,"selection"),"refine-1")));
        var result = service.complete(context,"静安寺","fill",(text,ctx) -> {
            throw new AssertionError("unexpected second search");
        }).join();
        assertNull(result.navigation());
        assertEquals("text",result.kind());
    }

    @ParameterizedTest
    @CsvSource({"classic,true,true,true,false", "classic,true,false,false,false",
            "classic,default,true,false,false", "omni,true,true,false,false",
            "classic,true,true,true,true", "classic,true,false,false,true", "classic,default,true,false,true"})
    void handshakeAndReadOnlyFallbackUseTheInstalledSource(String backend,String flag,boolean offered,boolean active,
                                                            boolean realtime) {
        var reads = new AtomicInteger();
        var props = new AppConfig.AutovoiceProperties(new AppConfig.AutovoiceProperties.Arbitration(5000,10),
                new AppConfig.AutovoiceProperties.Providers("deepseek","aliyun","aliyun"),
                new AppConfig.AutovoiceProperties.Secrets("","","","offline","","","","offline","test"),
                new AppConfig.AutovoiceProperties.Nlu("",100),null,null,null);
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(BusinessBackendConfig.class,ClassicBackendConfig.class,OmniBackendConfig.class)
                .withPropertyValues("autovoice.speech.backend="+backend, "autovoice.chat.realtime.enabled="+realtime)
                .withBean(AppConfig.AutovoiceProperties.class,() -> props)
                .withBean(TelemetryRecorder.class,() -> NoopTelemetryRecorder.INSTANCE)
                .withBean(SystemPromptStore.class,SystemPromptStore::new)
                .withBean(ChatSystemPromptStore.class,ChatSystemPromptStore::new)
                .withBean(McpSkillRegistry.class,() -> source(reads))
                .withBean(OkHttpClient.class,() -> new OkHttpClient.Builder().addInterceptor(chain -> {
                    var requestBody = new okio.Buffer();
                    chain.request().body().writeTo(requestBody);
                    var messages = JSON.readTree(requestBody.readUtf8()).path("messages");
                    var utterance = messages.get(messages.size() - 1).path("content").asText();
                    var args = utterance.equals("导航回家，先去上海天气博物馆")
                            ? JSON.writeValueAsString(Map.of("city","上海","destinations",List.of("家","上海天气博物馆"),"constraints",List.of()))
                            : JSON.writeValueAsString(Map.of("city","上海","destinations",List.of("上海天气博物馆")));
                    var tool = Map.of("id","t","type","function","function",Map.of("name","resolve_navigation","arguments",args));
                    var message = Map.of("role","assistant","content","已启动导航","tool_calls",List.of(tool));
                    var body = JSON.writeValueAsString(Map.of("choices",List.of(Map.of("message",message))));
                    return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                            .body(ResponseBody.create(body,MediaType.get("application/json"))).build();
                }).build());
        if (!"default".equals(flag)) runner = runner.withPropertyValues("autovoice.navigation.proposal-enabled="+flag);
        runner.run(app -> {
            var sessions = new SessionRegistry();
            var frames = new LinkedBlockingQueue<JsonNode>();
            var socket = mock(WebSocketSession.class);
            when(socket.isOpen()).thenReturn(true);
            when(socket.getId()).thenReturn("test");
            when(socket.getAttributes()).thenReturn(new ConcurrentHashMap<>());
            doAnswer(call -> {
                if (call.getArgument(0) instanceof TextMessage text) {
                    var frame = JSON.readTree(text.getPayload());
                    if (List.of("ready","reply","error").contains(frame.path("type").asText())) frames.add(frame);
                }
                return null;
            }).when(socket).sendMessage(any());
            try (var handler = new AppConfig().voiceGatewayHandler(app.getBean(OnlineSpeechProvider.class),
                    mock(TtsProvider.class),NluService.NONE,sessions,props,NoopTelemetryRecorder.INSTANCE,
                    app.getBean(NavigationRoutePreview.class),app.getBean(BusinessDialogue.class),
                    app.getBean(NavigationTurnService.class),
                    java.util.Optional.ofNullable(app.getBeanProvider(RealtimeChatProvider.class).getIfAvailable()))) {
                handler.afterConnectionEstablished(socket);
                var caps = new java.util.ArrayList<>(List.of("text_recognition_v1", BusinessTurn.CAPABILITY, BusinessTurn.EDIT));
                if (offered) caps.add(CAPABILITY);
                handler.handleMessage(socket,new TextMessage(GatewayCodec.encode("hello",
                        Map.of("client","test","protocolVersion","1.2","capabilities",caps))));
                var first = frames.poll(7, TimeUnit.SECONDS);
                assertNotNull(first, "Timed out waiting for ready");
                assertEquals("ready", first.path("type").asText(), first.toString());
                var ready = first.path("payload");
                assertEquals(active,ready.path("capabilities").toString().contains(CAPABILITY));
                assertEquals(active,ready.path("capabilities").toString().contains(BusinessTurn.EDIT));
                String session = ready.path("sessionId").asText();
                var input = JSON.createObjectNode().put("sessionId",session).put("text","导航到上海天气博物馆")
                        .put("requestId","request").put("utteranceId","utterance").put("segmentId","segment")
                        .put("language","zh-CN").put("inputSource","text").put("contextVersion",1);
                input.putObject("context");
                if (active) input.putObject("navigationContext").put("turnId","t1").putNull("base");
                handler.handleMessage(socket,new TextMessage(JSON.writeValueAsString(Map.of("type","text_request","payload",input))));
                var frame = frames.poll(7,TimeUnit.SECONDS);
                assertNotNull(frame);
                var payload = frame.path("payload");
                assertEquals("reply",frame.path("type").asText(),frame.toString());
                assertEquals(1,reads.get());
                assertFalse(payload.has("intent") || payload.has("actionId") || payload.toString().contains("已启动"));
                if (active) {
                    assertEquals("navigation",payload.path("kind").asText());
                    assertEquals("上海天气博物馆",payload.at("/navigationProposal/stops/0/candidates/0/name").asText());

                    for (boolean matching : List.of(true, false)) {
                        String id = matching ? "edit" : "stale";
                        input.put("requestId", id).put("segmentId", id).put("utteranceId", id)
                                .put("text", matching ? "添加途经点上海天气博物馆" : "添加途经点万达广场");
                        input.putObject("navigationContext").put("turnId", id).putNull("base");
                        var summary = input.putObject("turnContext").put("turnId", id).put("focus", "navigation");
                        summary.putObject("domains").putObject("navigation").put("status", "ACTIVE");
                        summary.putArray("history").addObject().put("user", "导航到上海天气博物馆").put("assistant", "好的");
                        handler.handleMessage(socket, new TextMessage(JSON.writeValueAsString(Map.of("type", "text_request", "payload", input))));
                        var result = frames.poll(7, TimeUnit.SECONDS);
                        assertNotNull(result);
                        assertEquals("reply", result.path("type").asText(), result.toString());
                        var edit = result.path("payload");
                        assertFalse(edit.has("intent") || edit.has("actionId") || edit.toString().contains("已启动"));
                        assertEquals(matching, edit.has("navigationProposal"), edit.toString());
                        if (!matching) {
                            assertFalse(edit.path("text").asText().contains("在设备上确认"));
                            assertTrue(edit.path("text").asText().contains("地点"));
                        }
                        if (matching) {
                            assertEquals("SEARCH", edit.at("/navigationProposal/purpose").asText());
                            assertEquals(1, edit.at("/navigationProposal/stops").size());
                        }
                        assertEquals(2, reads.get(), "history must not trigger a stale POI lookup");
                    }
                    input.put("requestId", "via").put("segmentId", "via").put("utteranceId", "via")
                            .put("text", "导航回家，先去上海天气博物馆");
                    input.remove("turnContext");
                    input.putObject("navigationContext").put("turnId", "via").putNull("base");
                    handler.handleMessage(socket, new TextMessage(JSON.writeValueAsString(Map.of("type", "text_request", "payload", input))));
                    var via = frames.poll(7,TimeUnit.SECONDS);
                    assertNotNull(via);
                    assertEquals("reply", via.path("type").asText(), via.toString());
                    var stops = via.at("/payload/navigationProposal/stops");
                    assertEquals(2, stops.size(), via.toString());
                    assertEquals("上海天气博物馆", stops.at("/0/candidates/0/name").asText());
                    assertEquals("home", stops.at("/1/savedRef").asText());
                    assertEquals(3, reads.get());
                } else {
                    assertEquals("text",payload.path("kind").asText());
                    assertTrue(payload.path("text").asText().contains("上海天气博物馆"));
                    assertFalse(payload.has("navigationProposal"));
                }
            }
        });
    }

    @ParameterizedTest
    @CsvSource({"再加个万达广场,true", "再加一个万达广场,true", "中途加个万达广场,true", "把第二站换成上海站,true",
            "给我添加途经点上海站,true", "新增一站万达广场,true", "在超市后面加万达,true", "超市之后再去万达,true",
            "东湖前先去爱情广场,true", "在第二站之前，先去万达,true", "午饭前先去广场,false",
            "八点前先去广场,false", "翻译东湖前先去广场,false",
            "在第二站后，再加上海站,true", "午饭后去开会,false", "午饭之后再去开会,false",
            "换一家加油站,true", "换个加油站,true", "刚才那个不要了，再帮我找个加油站,true",
            "超市不去了，再加个加油站,true", "翻译换一家加油站,false", "换个音乐,false",
            "播报天气,false", "翻译添加途经点,false"})
    void explicitEditsDuringActiveNavigationDoNotRequireFocus(String text, boolean editing) {
        var summary = BusinessTurn.parse(Map.of("turnId", "input", "history", List.of(),
                "domains", Map.of("navigation", Map.of("status", "ACTIVE"))), "input");
        var context = new SessionContext("s", "zh-CN", Map.of(BusinessTurn.FIELD, summary));
        assertFalse(NavigationEditParser.editingPlace(context, text));
        assertEquals(editing, NavigationEditParser.editingPlace(context.withAttr(BusinessTurn.EDIT, true), text));
    }

    @org.junit.jupiter.api.Test void afterAnchorSearchesOnlyTheNewPlace() {
        for (String text : List.of("爱情广场后添加途经点东湖。", "在爱情广场之后插入东湖", "爱情广场后加东湖")) {
            var args = JSON.createObjectNode();
            args.putArray("destinations").add("爱情广场").add("东湖");
            NavigationEditParser.bindBeforeTarget(args, text);
            assertEquals(List.of("东湖"), JSON.convertValue(args.path("destinations"), List.class));
            assertFalse(NavigationEditParser.matchesNewPlace(text, "爱情广场"));
        }
    }

    @org.junit.jupiter.api.Test void beforeAnchorSearchesOnlyTheNewPlace() {
        var args = JSON.createObjectNode().put("location", "test-fix").put("city", "上海");
        args.putArray("destinations").add("东湖").add("爱情广场");
        String text = "东湖前先去爱情广场";
        NavigationEditParser.bindBeforeTarget(args, text);
        assertEquals(List.of("爱情广场"), JSON.convertValue(args.path("destinations"), List.class));
        assertEquals("test-fix", args.path("location").asText());
        assertFalse(args.has("city"));
        assertFalse(NavigationEditParser.matchesNewPlace(text, "东湖"));
        assertTrue(NavigationEditParser.matchesNewPlace(text, "爱情广场"));
    }

    @org.junit.jupiter.api.Test void compoundEditMustNotLookUpTheDiscardedStopOrAnAnchor() {
        assertFalse(NavigationEditParser.matchesNewPlace("万达不要了，再找个加油站", "万达"));
        assertFalse(NavigationEditParser.matchesNewPlace("把万达换成超市", "万达"));
        assertFalse(NavigationEditParser.matchesNewPlace("在学校后面加万达", "学校"));
        assertTrue(NavigationEditParser.matchesNewPlace("刚才那个不要了，再帮我找个加油站", "加油站"));
        assertTrue(NavigationEditParser.matchesNewPlace("万达不去了，再加个车站", "车站"));
        assertTrue(NavigationEditParser.matchesNewPlace("换一家加油站", "加油站"));
        assertTrue(NavigationEditParser.matchesNewPlace("在学校后面加万达", "万达"));
    }

    static McpSkillRegistry source(AtomicInteger reads) {
        var config = new SkillConfig("test","test","","llm","","","","",true,1,List.of("navigation"));
        var platform = new SkillPlatformClient("","") {
            public List<SkillConfig> fetchEnabled() { return List.of(config); }
            public String fetchSystemPrompt() { return "offline"; }
            public String fetchChatSystemPrompt() { return ""; }
        };
        var tools = Map.of("maps_text_search",new FunctionTool("maps_text_search","","{}"),
                "maps_geo",new FunctionTool("maps_geo","","{}"));
        var registry = new McpSkillRegistry(platform,BusinessToolAssembly.dynamicInjector(),new SystemPromptStore(),
                new ChatSystemPromptStore(),60000,5000,(cfg,timeout)->McpToolSession.replay(cfg,tools,(name,args) -> {
                    assertEquals("maps_text_search",name);
                    reads.incrementAndGet();
                    return "{\"pois\":[{\"name\":\"上海天气博物馆\",\"city\":\"上海市\",\"location\":\"121.43,31.19\"}]}";
                }), BusinessToolAssembly.capabilities(null,NavigationSearchPolicy.DEFAULT));
        registry.refresh();
        return registry;
    }

    @org.junit.jupiter.api.Test void proposalsRequireSameEpochAndEvidenceUntilExactExpiry() throws Exception {
        var clock = mock(java.time.Clock.class);
        var start = java.time.Instant.parse("2026-12-12T01:02:03Z");
        when(clock.instant()).thenReturn(start);
        var verdict = new java.util.concurrent.atomic.AtomicReference<>(NavigationTurnService.Review.VALID);
        try (var registry = source(new AtomicInteger());
             var runtime = new com.autovoice.server.agentloop.AgentExecutionRuntime()) {
            var service = new NavigationTurnService(true, registry, runtime, clock, text -> false,
                    (connection, digest, version, resolution, ids, evidence) -> verdict.get());
            var link = new NavigationTurns.Connection("s", "epoch", service);
            var ctx = new SessionContext("s", "zh-CN", Map.of(NavigationTurns.CONNECTION, link,
                    NavigationTurns.INPUT, new NavigationTurns.Input("t1", null, null)));
            var proposal = service.complete(ctx, "导航去上海天气博物馆", "t1", (text, context) -> {
                var snapshot = registry.currentSnapshot();
                var bound = snapshot.capability(com.autovoice.server.navigationcap.NavigationCapability.Bound.class)
                        .orElseThrow();
                ToolCapability.Invocation.from(context).execute(bound, snapshot.version(), """
                        {"city":"上海","destinations":["上海天气博物馆"]}
                        """, ToolCallTrace.NONE);
                return CompletableFuture.completedFuture(Reply.ofText("已启动导航"));
            }).get(5, TimeUnit.SECONDS).navigation();
            var stop = proposal.stops().getFirst();
            var choice = (Map<?, ?>) ((List<?>) stop.get("candidates")).getFirst();
            Map<String,Object> request = Map.of("sessionId", "s", "queryRef", proposal.queryRef(),
                    "operationId", "op", "action", "REVALIDATE", "stopIds", List.of(stop.get("stopId")),
                    "candidateIds", List.of(choice.get("id")), "evidenceRefs", List.of(choice.get("evidenceRef")),
                    "navigationContext", Map.of("turnId", "t2", "base",
                            Map.of("taskId", "task1", "revision", 2, "interactionId", "i1"), "expectationId", "e1"));
            for (String key : List.of("sessionId", "queryRef", "candidateIds", "evidenceRefs")) {
                var bad = new java.util.HashMap<>(request);
                if (key.equals("sessionId")) bad.put(key, "other");
                else if (key.equals("queryRef")) bad.put(key, java.util.UUID.randomUUID().toString());
                else bad.put(key, List.of("a".repeat(64)));
                var caller = new NavigationTurns.Connection((String) bad.get("sessionId"), "epoch", service);
                var rejected = service.query(caller, bad).join();
                assertEquals(key.endsWith("s") ? "CHANGED" : "EXPIRED", rejected.get("status"), key);
                assertFalse(rejected.containsKey("evidenceRefs"));
            }
            var reconnected = new NavigationTurns.Connection("s", "new", service);
            assertEquals("EXPIRED", service.query(reconnected, request).join().get("status"));
            when(clock.instant()).thenReturn(start.plusSeconds(180).minusMillis(1));
            for (var state : NavigationTurnService.Review.values()) {
                verdict.set(state);
                var result = service.query(link, request).join();
                assertEquals(state.name(), result.get("status"));
                assertEquals(state == NavigationTurnService.Review.VALID, result.containsKey("evidenceRefs"));
            }
            verdict.set(NavigationTurnService.Review.VALID);
            when(clock.instant()).thenReturn(start.plusSeconds(180));
            assertEquals("EXPIRED", service.query(link, request).join().get("status"));
        }
    }

    @org.junit.jupiter.api.Test void boundedStoreEvictsOldestAndRefinementCannotExtendOriginalLease() {
        var clock = mock(java.time.Clock.class);
        var start = java.time.Instant.parse("2026-12-12T01:02:03Z");
        when(clock.instant()).thenReturn(start);
        var store = new NavigationSnapshotStore<String>(clock);
        var link = new NavigationTurns.Connection("session", "generation", null);
        var deadline = store.deadline();
        assertEquals(start.plusSeconds(180), deadline);
        for (int i = 0; i < 2048; i++) store.publish("q" + i, link, "read", deadline, StageGate.OPEN);
        assertNotNull(store.find(link, "q0"));
        assertThrows(StageGate.Revoked.class, () -> store.publish("denied", link, "late", deadline, () -> false));
        assertNotNull(store.find(link, "q0"));
        when(clock.instant()).thenReturn(start.plusSeconds(179));
        store.publish("refined", link, "updated", store.find(link, "q1").expires(), StageGate.OPEN);
        assertEquals(2048, store.size());
        assertNull(store.find(link, "q0"));
        assertEquals("updated", store.find(link, "refined").read());
        when(clock.instant()).thenReturn(deadline);
        assertNull(store.find(link, "refined"));
        store.publish("new", link, "new", store.deadline(), StageGate.OPEN);
        assertEquals(1, store.size());
    }
}
