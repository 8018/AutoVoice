package com.autovoice.server.gateway;

import com.autovoice.server.contracts.*;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.web.socket.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.awaitility.Awaitility.await;

class ProviderAuthorityTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static VoiceGatewayHandler gateway(OnlineSpeechProvider provider, long timeout) {
        return new VoiceGatewayHandler(provider, (t,c) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                NluService.NONE, new SessionRegistry(), GatewayOptions.builder()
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

        void audio() throws Exception {
            send("audio_start", Map.of("sessionId",sid,"sampleRate",16000,"channels",1,"encoding","pcm_s16le",
                    "segmentId","seg-u","utteranceId","u"));
            handler.handleMessage(socket, new BinaryMessage(new byte[]{1}));
            send("audio_end", Map.of("sessionId",sid,"durationMs",640));
        }

        void next() throws Exception {
            send("text_request", Map.of("sessionId",sid,"requestId","new","utteranceId","new","segmentId","seg-new",
                    "text","新的文本","language","zh-CN","inputSource","text","contextVersion",1,"context",Map.of()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"resume","different","overlap"})
    void travelGW(String mode) throws Exception {
        boolean resume = !mode.equals("different");
        boolean overlap = mode.equals("overlap");
        var pending = new CompletableFuture<Reply>();
        var calls = new AtomicInteger();
        var reply = Reply.ofAction(Intent.of("1.0","travel","plan_guide",Map.of("city",SlotValue.stringValue("北京"),
                "days",SlotValue.number(2)),1,"llm.plan_travel",null),"ok");
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"北京两日游\"}}]}\n\ndata: [DONE]\n\n"));
            var cls = Class.forName("com.autovoice.server.app.TravelGuideService");
            var ctor = cls.getDeclaredConstructor(OkHttpClient.class,String.class,String.class,String.class,String.class);
            ctor.setAccessible(true);
            var service = (TravelGuideProvider) ctor.newInstance(new OkHttpClient(),"","key","",server.url("/").toString());
            var field = cls.getDeclaredField("tasks");
            field.setAccessible(true);
            var tasks = (Map<?,?>) field.get(service);
            var provider = new ClassicOnlineSpeechProvider((pcm,ctx) -> "plan", (t,ctx) ->
                    calls.incrementAndGet() == 1 ? pending : CompletableFuture.completedFuture(reply), service);
            try (var close = (AutoCloseable) service; var h = gateway(provider,8000)) {
                var a = new Client(h,"");
                a.audio();
                await().until(() -> pending.getNumberOfDependents() > 0);
                if (!overlap) h.afterConnectionClosed(a.socket, CloseStatus.NORMAL);
                var b = new Client(h,resume ? a.sid : "");
                assertEquals(resume, b.sid.equals(a.sid));
                b.audio();
                b.waitFor("reply");
                var tickets = h.handshake().connection(b.socket).travelReady;
                assertEquals(1,tickets.size());
                var task = tasks.values().iterator().next();
                assertTrue(pending.complete(reply));
                if (overlap) {
                    a.waitFor("reply");
                    assertEquals(2,tasks.size());
                    h.afterConnectionClosed(a.socket, CloseStatus.NORMAL);
                }
                assertEquals(1,tasks.size());
                assertTrue(tasks.containsValue(task),"late A removed B");
                for (int i=0; i<2; i++) b.send("travel_start",Map.of("segmentId","seg-u","utteranceId","u"));
                await().until(() -> tasks.isEmpty() && tickets.isEmpty());
                await().until(() -> b.frames.stream().anyMatch(f -> "complete".equals(f.at("/payload/operation").asText())));
                var frames = b.frames.stream().filter(f -> "document_stream".equals(f.path("type").asText())).toList();
                assertEquals(List.of("start","delta","complete"),frames.stream().map(f -> f.at("/payload/operation").asText()).toList());
                assertEquals("北京两日游",frames.get(1).at("/payload/text").asText());
                assertEquals(1,server.getRequestCount());
            }
        }
    }

    static java.util.stream.Stream<Arguments> edge() {
        return List.of("cancel","replace","timeout","disconnect").stream().flatMap(reason ->
                List.of("classic","hybrid","chat").stream().map(mode -> Arguments.of(reason,mode)));
    }

    @ParameterizedTest
    @MethodSource
    void edge(String reason, String mode) throws Exception {
        var source = new CompletableFuture<String>();
        var model = new CopyOnWriteArrayList<String>();
        var tools = new CopyOnWriteArrayList<String>();
        var prepared = new CopyOnWriteArrayList<String>();
        TravelGuideProvider guides = new TravelGuideProvider() {
            @Override public Reply prepare(Reply reply, String text, SessionContext ctx, String id, OnlineAudioSink sink) {
                prepared.add(text);
                return reply;
            }
        };
        StreamingAsrProvider asr = (ctx,sink) -> new StreamingAsrSession() {
            public void append(byte[] pcm) {}
            public void cancel() {}
            public CompletableFuture<String> finish() { return source; }
        };
        ToolExecutor tool = (name,input) -> {
            tools.add(input);
            return "ok";
        };
        LlmProvider llm = (t,c) -> {
            model.add(t);
            return CompletableFuture.completedFuture(Reply.ofText(tool.execute("echo", t)));
        };
        var classic = new ClassicOnlineSpeechProvider(asr,llm,guides);
        try (var hybrid = new HybridBusinessChatSpeechProvider(asr,llm,classic,null,guides);
             var h = gateway(mode.equals("classic") ? classic : hybrid,reason.equals("timeout") ? 800 : 5000)) {
            var a = new Client(h,"");
            a.audio();
            await().until(() -> source.getNumberOfDependents() > 0);
            var state = h.handshake().connection(a.socket);
            switch (reason) {
                case "cancel" -> {
                    a.send("cancel_turn",Map.of("segmentId","seg-u","reason","user"));
                    await().until(() -> a.frames.toString().contains("CANCELLED"));
                }
                case "replace" -> {
                    a.next();
                    a.waitFor("reply");
                    await().until(() -> a.frames.toString().contains("SUPERSEDED"));
                }
                case "timeout" -> a.waitFor("reply");
                case "disconnect" -> h.afterConnectionClosed(a.socket,CloseStatus.NORMAL);
                default -> fail(reason);
            }
            if (reason.equals("disconnect")) assertTrue(state.connExecutor.awaitTermination(3,TimeUnit.SECONDS));
            else state.connExecutor.submit(() -> {}).get(3,TimeUnit.SECONDS);
            assertTrue(source.complete(mode.equals("chat") ? "陪我聊聊天" : "今天温度如何"));
            var expected = reason.equals("replace") ? List.of("新的文本") : List.<String>of();
            assertEquals(expected,model,"late ASR started model");
            assertEquals(expected,tools);
            assertEquals(expected,prepared);
            assertTrue(state.travelReady.isEmpty());

            var next = reason.equals("disconnect") ? new Client(h,a.sid) : a;
            assertEquals(a.sid,next.sid);
            int before = model.size();
            if (reason.equals("replace")) {
                next.send("text_request", Map.of("sessionId",next.sid,"requestId","last","utteranceId","last",
                        "segmentId","seg-last","text","继续","language","zh-CN","inputSource","text",
                        "contextVersion",1,"context",Map.of()));
            } else next.next();
            h.handshake().connection(next.socket).connExecutor.submit(() -> {}).get(3,TimeUnit.SECONDS);
            assertEquals(before + 1,model.size(),"next request lost business route");
        }
    }

    @org.junit.jupiter.api.Test
    void cancellationDuringEnrichmentBlocksDeferredModel() throws Exception {
        var enrichment = new CompletableFuture<SessionContext>();
        var started = new CompletableFuture<SessionContext>();
        var model = new AtomicInteger();
        var classic = new ClassicOnlineSpeechProvider((pcm,ctx) -> "北京两日游", (t,c) -> {
            model.incrementAndGet();
            return CompletableFuture.completedFuture(Reply.ofText("late"));
        }, TravelGuideProvider.NONE, ctx -> {
            started.complete(ctx);
            return enrichment;
        });
        try (var h = gateway(classic,5000)) {
            var a = new Client(h,"");
            a.audio();
            var context = started.get(3,TimeUnit.SECONDS);
            await().until(() -> enrichment.getNumberOfDependents() > 0);
            a.send("cancel_turn",Map.of("segmentId","seg-u","reason","user"));
            await().until(() -> a.frames.toString().contains("CANCELLED"));
            assertTrue(enrichment.complete(context));
            assertEquals(0,model.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void ordinaryNluWinLeavesModelRunning(boolean omni) throws Exception {
        var model = new CompletableFuture<Reply>();
        LlmProvider llm = (t,c) -> model;
        var classic = new ClassicOnlineSpeechProvider((pcm,ctx) -> "打开空调",llm);
        NluService nlu = input -> CompletableFuture.completedFuture(Optional.of(new NluHit(input,
                Intent.of("1.0","climate","power_on",Map.of(),1,"rexuninlu",null))));
        try (var hybrid = new HybridBusinessChatSpeechProvider((pcm,ctx) -> "打开空调",llm,classic);
             var h = new VoiceGatewayHandler(omni ? hybrid : classic,(t,c) -> Reply.ofAudio("audio/wav",new byte[]{1}),
                     nlu,new SessionRegistry(),GatewayOptions.builder().safetyTimeoutMs(5000).build())) {
            var a = new Client(h,"");
            a.audio();
            a.waitFor("reply");
            assertTrue(a.frames.toString().contains("power_on"),a.frames::toString);
            await().until(() -> model.getNumberOfDependents() > 0);
            assertTrue(model.complete(Reply.ofText("late")));
        }
    }
}
