package com.autovoice.server.gateway;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.asr.*;
import com.autovoice.server.contracts.dialogue.*;
import com.autovoice.server.businesscatalog.speech.*;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class Turn08ServerTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String BACKEND = System.getenv("AUTOVOICE_SPEECH_BACKEND");

    @Test void trace() throws Exception {
        AsrProvider asr = (pcm,ctx) -> { throw new AssertionError("unexpected ASR"); };
        LlmProvider llm = (text,ctx) -> { throw new AssertionError("unexpected LLM"); };
        var classic = new ClassicOnlineSpeechProvider(asr, llm);
        OnlineSpeechProvider real = switch (BACKEND) {
            case "classic" -> classic;
            case "omni" -> new HybridBusinessChatSpeechProvider(asr,
                    BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), classic);
            default -> throw new AssertionError(BACKEND);
        };
        System.out.println("backend=" + BACKEND + " provider=" + real.getClass());
        try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(120000);
            Files.writeString(Path.of(System.getenv("P_PORT")), "" + listener.getLocalPort());
            try (var peer = listener.accept()) {
                peer.setSoTimeout(30000);
                var in = new BufferedReader(new InputStreamReader(peer.getInputStream(), UTF_8));
                var out = new PrintWriter(peer.getOutputStream(), true, UTF_8);
                for (String point : List.of("CONTROL","BEFORE","QUEUED","WRITTEN","EXECUTED","LEGACY"))
                    exercise(point, real, in, out);
            }
        } finally {
            if (real instanceof AutoCloseable closeable) closeable.close();
        }
    }

    static class Transport extends WebSocketSessionDecorator {
        final CountDownLatch release;
        final BlockingQueue<JsonNode> ready = new LinkedBlockingQueue<>();
        final List<JsonNode> writes = new CopyOnWriteArrayList<>();
        Transport(boolean blocked) {
            super(DialogueWireRuntimeTest.session(new ArrayList<>()));
            release = new CountDownLatch(blocked ? 1 : 0);
        }
        @Override public void sendMessage(WebSocketMessage<?> message) throws IOException {
            var frame = JSON.readTree(((TextMessage)message).getPayload());
            if (frame.path("type").asText().equals("ready")) {
                var payload = frame.path("payload");
                System.out.println("READY capabilities=" + payload.path("capabilities"));
                ready.add(payload);
                try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new IOException(ex); }
            }
            if ("ready".equals(frame.path("type").asText())) return;
            writes.add(frame);
            System.out.println("WRITE " + frame);
        }
        List<JsonNode> outputs(String id) {
            return writes.stream().filter(f -> !Set.of("ready","turn_terminal").contains(f.path("type").asText()))
                    .filter(f -> f.toString().contains(id)).toList();
        }
    }

    // Observe the actual FIFO entry while the preceding ready write owns the transport.
    static String queued(ConnectionWriter writer, String id) throws Exception {
        var field = ConnectionWriter.class.getDeclaredField("queue");
        field.setAccessible(true);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            synchronized (writer) {
                for (Object entry : (Deque<?>)field.get(writer)) {
                    var method = entry.getClass().getDeclaredMethod("frame");
                    method.setAccessible(true);
                    var frame = (OutboundFrame)method.invoke(entry);
                    if (frame.kind() == OutboundFrame.Kind.REPLY && frame.text().contains(id))
                        return writer.snapshot() + " " + frame.text();
                }
            }
            Thread.sleep(1);
        } while (System.nanoTime() < end);
        throw new AssertionError(writer.snapshot());
    }

    static void send(VoiceGatewayHandler handler, Transport ws, String session, String id) throws Exception {
        UUID.fromString(id);
        String request = GatewayCodec.encode("text_request", Map.of("sessionId",session,
                "requestId",id,"utteranceId",id,"segmentId","text-"+id,"language","zh-CN",
                "text","退出对话","inputSource","text","contextVersion",1,"context",Map.of()));
        System.out.println("INPUT " + request);
        handler.handleMessage(ws,new TextMessage(request));
    }

    static void exercise(String point, OnlineSpeechProvider real, BufferedReader in, PrintWriter out) throws Exception {
        System.out.println("POINT " + point);
        boolean before = point.equals("BEFORE"), queued = point.equals("QUEUED");
        boolean written = !before && !queued;
        var held = new CompletableFuture<OnlineSpeechResult>();
        var result = new CompletableFuture<OnlineSpeechResult>();
        var ws = new Transport(queued);
        out.println(point);
        String old = in.readLine();
        var provider = (OnlineSpeechProvider)java.lang.reflect.Proxy.newProxyInstance(
                real.getClass().getClassLoader(), new Class<?>[]{OnlineSpeechProvider.class,OnlineTextProvider.class},
                (proxy,method,args) -> {
                    if (!method.getName().equals("processText")) return method.invoke(real,args);
                    var answer = ((OnlineTextProvider)real).processText((String)args[0],(SessionContext)args[1],
                            (String)args[2],(OnlineAudioSink)args[3]);
                    if (before && old.equals(args[2])) {
                        answer.whenComplete((r,e) -> {
                            if (e == null) result.complete(r); else result.completeExceptionally(e);
                        });
                        return held;
                    }
                    return answer;
                });
        try (var handler = new VoiceGatewayHandler(provider,(text,ctx) -> {throw new AssertionError();},
                TurnRecognizer.NONE,new SessionRegistry(),GatewayOptions.builder().turnTerminalEnabled(true).build())) {
            handler.afterConnectionEstablished(ws);
            var caps = new ArrayList<>(List.of("text_recognition_v1"));
            if (!point.equals("LEGACY")) caps.add("turn_terminal_v1");
            handler.handleMessage(ws,new TextMessage(GatewayCodec.encode("hello",
                    Map.of("client","test","protocolVersion","1.2","capabilities",caps))));
            var ready = ws.ready.poll(3,TimeUnit.SECONDS);
            assertNotNull(ready);
            assertEquals(!point.equals("LEGACY"),ready.path("capabilities").toString().contains("turn_terminal_v1"));
            String session = ready.path("sessionId").asText();
            var writer = handler.handshake().connection(ws).writer.writer;
            send(handler,ws,session,old);
            if (before) {
                assertEquals("action",result.get(3,TimeUnit.SECONDS).reply().kind());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (ws.outputs(old).isEmpty() && System.nanoTime() < end) Thread.sleep(1);
                assertTrue(writer.awaitSettled(2,TimeUnit.SECONDS));
                assertFalse(held.isDone());
                System.out.println("provider result withheld before semantic confirmation " + old);
            } else if (queued) System.out.println("FIFO " + queued(writer,old));
            else awaitReply(ws,writer,old);
            var prior = ws.outputs(old);
            assertEquals(written ? List.of("decision","reply") : before ? List.of("pending") : List.of(),types(prior));
            out.println(written ? prior.getLast().toString() : "HELD");
            if (point.equals("CONTROL")) {
                assertEquals("APPLIED",in.readLine());
                return;
            }
            String next = in.readLine();
            assertNotEquals(old,next);
            send(handler,ws,session,next);
            if (before) held.complete(result.join());
            ws.release.countDown();
            awaitReply(ws,writer,next);
            assertEquals(prior,ws.outputs(old));
            assertEquals(List.of("decision","reply"),types(ws.outputs(next)));
            assertTrue(ws.writes.stream().allMatch(f -> Set.of("pending","decision","reply","ready","turn_terminal").contains(f.path("type").asText())));
            assertEquals(written ? 0 : 1,ws.writes.stream().filter(f -> f.path("type").asText().equals("turn_terminal")
                    && f.toString().contains(old) && f.toString().contains("SUPERSEDED")).count());
            System.out.println(point + " oldOutputBefore=" + prior.size() + " oldOutputAfter=" + ws.outputs(old).size());
            out.println(ws.outputs(next).getLast());
        } finally { ws.release.countDown(); }
    }

    static List<String> types(List<JsonNode> frames) {
        return frames.stream().map(f -> f.path("type").asText()).toList();
    }

    static void awaitReply(Transport ws, ConnectionWriter writer, String id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!types(ws.outputs(id)).contains("reply") && System.nanoTime() < end) Thread.sleep(1);
        assertTrue(writer.awaitSettled(2,TimeUnit.SECONDS));
        assertEquals("reply",ws.outputs(id).getLast().path("type").asText());
    }
}
