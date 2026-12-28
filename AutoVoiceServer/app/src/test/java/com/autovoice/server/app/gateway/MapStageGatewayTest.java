package com.autovoice.server.app.gateway;

import com.autovoice.server.gateway.GatewayProbe;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.contracts.tools.ToolExecutor;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.ToolCallTrace;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.dialogue.LlmProvider;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.TurnIndex;

import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.*;
import com.autovoice.server.app.BusinessBackendConfig;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.RegistrySnapshot;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.MapBindingFixture;
import com.autovoice.server.gateway.TurnRecognizer;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.web.socket.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.awaitility.Awaitility.await;

class MapStageGatewayTest {
    static List<String> scenarios() {
        List<String> cases = new ArrayList<>();
        for (String backend : List.of("classic", "hybrid"))
            for (String stop : List.of("control", "cancel", "disconnect", "replace", "deadline"))
                cases.add(backend + "-" + stop);
        return cases;
    }

    static List<String> locations() {
        var cases = new ArrayList<String>();
        for (String k : scenarios()) {
            cases.add(k);
            cases.add("queued-" + k);
            cases.add("converted-" + k);
            if (k.endsWith("control")) {
                cases.add("gcj-" + k);
                cases.add("absent-" + k);
            }
        }
        return cases;
    }

    static List<String> searches() {
        return scenarios().stream().flatMap(k -> java.util.stream.Stream.of(k, "amap-" + k)).toList();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static VoiceGatewayHandler gateway(OnlineSpeechProvider provider, long timeout) {
        return new VoiceGatewayHandler(provider, (t,c) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                TurnRecognizer.NONE, new SessionRegistry(), GatewayOptions.builder()
                .safetyTimeoutMs(timeout).turnTerminalEnabled(true).build());
    }

    private static final class Client {
        final WebSocketSession socket = mock(WebSocketSession.class);
        final List<JsonNode> frames = new CopyOnWriteArrayList<>();
        final VoiceGatewayHandler handler;
        final String sid;

        Client(VoiceGatewayHandler handler, String resume) throws Exception {
            this.handler = handler;
            when(socket.getId()).thenReturn(UUID.randomUUID().toString());
            when(socket.isOpen()).thenReturn(true);
            doAnswer(call -> {
                if (call.getArgument(0) instanceof TextMessage msg) frames.add(JSON.readTree(msg.getPayload()));
                return null;
            }).when(socket).sendMessage(any());
            handler.afterConnectionEstablished(socket);
            send("hello", Map.of("client","lab","protocolVersion","1.2","sessionId",resume,
                    "capabilities",List.of("turn_terminal_v1")));
            waitFor("ready");
            sid = frames.getFirst().at("/payload/sessionId").asText();
        }

        void send(String type, Map<String, ?> payload) throws Exception {
            handler.handleMessage(socket, new TextMessage(JSON.writeValueAsString(Map.of("type",type,"payload",payload))));
        }

        void waitFor(String type) {
            await().until(() -> frames.stream().anyMatch(f -> type.equals(f.path("type").asText())));
        }

        void audio(String crs) throws Exception {
            var start = new HashMap<String, Object>(Map.of("sessionId", sid, "sampleRate", 16000, "channels", 1,
                    "encoding", "pcm_s16le", "segmentId", "seg-u", "utteranceId", "u"));
            if (crs != null) start.put("locationContext", Map.of("version", 1, "latitude", 39.91,
                    "longitude", 116.38, "coordinateSystem", crs, "capturedAtEpochMs", System.currentTimeMillis()-1000,
                    "ageMs", 1000, "accuracyMeters", 25, "source", "live"));
            send("audio_start", start);
            handler.handleMessage(socket, new BinaryMessage(new byte[]{1}));
            send("audio_end", Map.of("sessionId",sid,"durationMs",640));
        }

        void next() throws Exception {
            send("text_request", Map.of("sessionId",sid,"requestId","new","utteranceId","new","segmentId","seg-new",
                    "text","新的文本","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of()));
        }
    }

    private static Object fieldValue(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static ThreadPoolExecutor pool(Object owner, String name) throws Exception {
        return (ThreadPoolExecutor) fieldValue(owner,name);
    }

    private static long replies(Client client, String segment) {
        return client.frames.stream().filter(f -> "reply".equals(f.path("type").asText())
                && segment.equals(f.at("/payload/segmentId").asText())).count();
    }

    private static void stop(Client a, String kind, GatewayProbe.Owner owner) throws Exception {
        if (kind.endsWith("control")) return;
        if (kind.endsWith("deadline")) a.waitFor("reply");
        else if (kind.endsWith("disconnect")) a.handler.afterConnectionClosed(a.socket, CloseStatus.NORMAL);
        else if (kind.endsWith("replace")) a.next();
        else a.send("cancel_turn", Map.of("segmentId", "seg-u", "reason", "user"));
        var reason = owner.revocation().get(3, TimeUnit.SECONDS);
        assertEquals(kind.endsWith("replace") ? "SUPERSEDED" :
                kind.endsWith("disconnect") ? "CONNECTION_CLOSED" : "CANCELLED", reason);
        assertFalse(owner.operations().tryStart());
        if (kind.endsWith("deadline")) assertEquals(0, owner.deadline().remainingNanos());
    }

    private static void checkNext(Client a, String kind, GatewayProbe state,
                                  HybridBusinessChatSpeechProvider hybrid) throws Exception {
        var next = kind.endsWith("disconnect") ? new Client(a.handler, a.sid) : a;
        if (!kind.endsWith("replace")) next.next();
        await().until(() -> replies(next, "seg-new") == 1);
        var current = GatewayProbe.connection(a.handler, next.socket);
        var active = (TurnIndex<?>) fieldValue(hybrid, "active");
        await().until(() -> active.size() == 0 && !current.snapshot().processing()
                && !current.snapshot().queued());
        assertTrue(state.travelReadyEmpty() && current.travelReadyEmpty());
        assertEquals(kind.endsWith("control") || kind.endsWith("deadline") ? 1 : 0, replies(a, "seg-u"));
        a.handler.afterConnectionClosed(next.socket, CloseStatus.NORMAL);
        assertTrue(state.ownersEmpty() && current.ownersEmpty());
    }

    @ParameterizedTest @MethodSource("locations")
    void location(String kind) throws Exception {
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>().orTimeout(9,TimeUnit.SECONDS);
        List<String> calls=new CopyOnWriteArrayList<>();
        boolean converted = kind.startsWith("converted");
        Runnable barrier = () -> {
            if (entered.complete(null)) release.join();
        };
        var binding = MapBindingFixture.make(null, path -> {
            calls.add(path);
            if (!converted) barrier.run();
        }, () -> {
            if (converted) barrier.run();
        });
        var registry = mock(McpSkillRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        when(registry.currentSnapshot()).thenReturn(snapshot);
        when(snapshot.capability(NavigationCapability.Bound.class)).thenReturn(Optional.of(binding));
        var loc = new BusinessBackendConfig().locationContextEnricher(registry);
        var model = new AtomicInteger();
        LlmProvider llm = (text, context) -> {
            if (!text.contains("新的文本")) model.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("ok"));
        };
        var classic = new ClassicOnlineSpeechProvider((pcm,c)->"查天气",llm,TravelGuideProvider.NONE,loc);
        boolean deadline=kind.contains("deadline"), queued=kind.contains("queued"), control=kind.contains("control");
        try(var close=(AutoCloseable)loc;var hybrid=new HybridBusinessChatSpeechProvider((pcm,c)->"查天气",
                BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic, null, loc);
                var h=gateway(kind.contains("classic")?classic:hybrid,deadline?1100:6000)){
            var a=new Client(h,"");
            var pool = pool(loc, "workers");
            assertEquals(4, pool.getCorePoolSize());
            if (queued) {
                for (int i = 0; i < 4; i++) pool.execute(release::join);
                await().until(() -> pool.getActiveCount() == 4);
            }
            boolean absent = kind.startsWith("absent"), gcj = kind.startsWith("gcj");
            var original = GatewayProbe.connection(h, a.socket);
            a.audio(absent ? null : gcj ? "GCJ02" : "WGS84");
            if (queued) await().until(() -> pool.getQueue().size() == 1);
            else if (!absent) entered.get(4, TimeUnit.SECONDS);
            if (!absent) {
                var owner = GatewayProbe.connection(h, a.socket).firstOwner();
                stop(a, kind, owner);
            }
            assertEquals(queued || absent ? 0 : 1, calls.size());
            release.complete(null);
            if (control) a.waitFor("reply");
            await().until(() -> pool.getActiveCount() == 0 && pool.getQueue().isEmpty());
            assertTrue(((Set<?>) fieldValue(loc, "pending")).isEmpty());
            if (queued && !control || absent) verifyNoInteractions(registry);
            else verify(registry).currentSnapshot();
            var cache = (Map<?, ?>) fieldValue(fieldValue(binding, "planner"), "locationCache");
            assertEquals(control && !absent ? 1 : 0, cache.size());
            var expected = absent || queued && !control ? List.of() : gcj ? List.of("/v3/geocode/regeo")
                    : control ? List.of("/v3/assistant/coordinate/convert", "/v3/geocode/regeo")
                    : List.of("/v3/assistant/coordinate/convert");
            checkNext(a, kind, original, hybrid);
            assertEquals(expected, calls);
            assertEquals(control ? 1 : 0, model.get());
        } finally { release.complete(null); }
    }
    @ParameterizedTest @MethodSource("searches")
    void nested(String kind) throws Exception {
        boolean deadline=kind.endsWith("deadline"),control=kind.endsWith("control");
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>().orTimeout(12,TimeUnit.SECONDS);
        var paths = new CopyOnWriteArrayList<String>();
        var scoped = new java.util.concurrent.atomic.AtomicReference<StageGate>();
        var finished = new CompletableFuture<Boolean>();
        var count = new AtomicInteger();
        try(var server=new MockWebServer();var runtime=new com.autovoice.server.agentloop.AgentExecutionRuntime()){
            server.setDispatcher(new okhttp3.mockwebserver.Dispatcher(){
                public MockResponse dispatch(okhttp3.mockwebserver.RecordedRequest req){
                    paths.add(req.getPath());
                    if(req.getPath().equals("/outer")){
                        if(req.getBody().readUtf8().contains("新的文本") || count.incrementAndGet()>1)
                            return new MockResponse().setBody("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}");
                        return new MockResponse().setBody("""
                         {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-1","type":"function","function":{"name":"t","arguments":"{}"}}]}}]}
                         """);
                    }
                    if(req.getPath().contains("search")){
                        entered.complete(null);release.join();
                        return new MockResponse().setBody("{\"results\":[{\"url\":\"https://example.org/foo\",\"content\":\"上海博物馆 地址 人民大道201号\"}]}");
                    }
                    return new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"{\\\"pois\\\":[]}\"}}]}");
                }
            });
            server.start(java.net.InetAddress.getByName("127.0.0.1"),0);
            var url="http://127.0.0.1:"+server.getPort()+"/";
            boolean amap = kind.startsWith("amap");
            var bound = MapBindingFixture.make(amap ? null : url, path -> {
                paths.add(path);
                if (entered.complete(null)) release.join();
            }, () -> fail("unexpected location conversion"));
            ToolExecutor tool=new ToolExecutor(){
                public String execute(String n,String a){throw new AssertionError();}
                public String execute(String n,String a,ToolCallTrace trace){
                    scoped.set(trace.stages());
                    try {
                        bound.query("找上海博物馆","{\"destinations\":[\"上海博物馆\"],\"city\":\"上海\"}",trace);
                        finished.complete(false);
                        return "ok";
                    } catch (StageGate.Revoked revoked) {
                        finished.complete(true);
                        throw revoked;
                    } catch (RuntimeException error) {
                        finished.completeExceptionally(error);
                        throw error;
                    }
                }
            };
            var deep = new com.autovoice.server.llm.DeepSeekLlmProvider(new GatewayModelTransport(new OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()),"test",url+"outer",(id,event)->{},
                ()->List.of(new FunctionTool("t","probe","{}",ToolExecutionTraits.INDEPENDENT_QUERY)),20000,tool,null,runtime);
            var classic = new ClassicOnlineSpeechProvider((p,c)->"找上海博物馆",deep);
            try (deep; var hybrid = new HybridBusinessChatSpeechProvider((p,c) -> "找上海博物馆",
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic);
                 var h = gateway(kind.contains("classic") ? classic : hybrid, deadline ? 1700 : 9000)) {
                var a = new Client(h, "");
                a.audio(null);
                entered.get(6,TimeUnit.SECONDS);
                var state = GatewayProbe.connection(h, a.socket);
                var owner = state.firstOwner();
                assertSame(owner.operations(), scoped.get());
                stop(a, kind, owner);
                release.complete(null);
                assertEquals(!control, finished.get(6, TimeUnit.SECONDS));
                if (control) a.waitFor("reply");
                checkNext(a, kind, state, hybrid);
                for (var executor : List.of(pool(deep, "executorService"), pool(runtime, "budgets"), pool(runtime, "toolReads")))
                    await().until(() -> executor.getActiveCount() == 0 && executor.getQueue().isEmpty());
                assertTrue(((Set<?>) fieldValue(runtime, "pending")).isEmpty());
                assertTrue(((Set<?>) fieldValue(deep, "pending")).isEmpty());
                assertEquals(control ? 2 : 1, count.get(), paths.toString());
                assertEquals(count.get() + 1, Collections.frequency(paths, "/outer"));
                assertEquals(1, Collections.frequency(paths, amap ? "maps_text_search" : "/tools/search"));
                assertEquals(control ? 1 : 0, Collections.frequency(paths, amap ? "maps_geo" : "/chat/completions"), paths.toString());
            } finally { release.complete(null); }
        }
    }
}
