package com.autovoice.server.app;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.businesscatalog.speech.OnlineAudioSink;

import com.autovoice.server.businesscatalog.TravelGuideProvider;

import com.autovoice.server.app.health.HealthController;
import com.autovoice.server.app.health.ServiceReadiness;
import com.autovoice.server.contracts.*;
import com.autovoice.server.gateway.GatewayOptions;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.gateway.TurnRecognizer;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = TravelDrainTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TravelDrainTest {
    @Configuration
    @EnableAutoConfiguration
    static class Config {
        @Bean Guide guide() { return new Guide(); }
        @Bean VoiceGatewayHandler gateway(Guide guide) {
            var provider = new ClassicOnlineSpeechProvider((pcm, ctx) -> "plan",
                    (text, ctx) -> CompletableFuture.completedFuture(marker()), guide);
            return new VoiceGatewayHandler(provider, (text, ctx) -> Reply.ofAudio("audio/wav", new byte[]{1}),
                    TurnRecognizer.NONE, new SessionRegistry(),
                    GatewayOptions.builder().turnTerminalEnabled(true).drainTimeoutMs(2500).build());
        }
        @Bean HealthController health(VoiceGatewayHandler gateway) {
            return new HealthController(new ServiceReadiness(System::currentTimeMillis, 2500), gateway);
        }
    }

    static Reply marker() {
        return Reply.ofAction(
                Intent.of("1.0", "travel", "plan_guide", Map.of("city", SlotValue.stringValue("北京"),
                "days", SlotValue.number(2)), 1, "llm.plan_travel", null), "ok");
    }

    static class Guide implements TravelGuideProvider, AutoCloseable {
        final CountDownLatch remote = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        volatile boolean fail, legacy;
        volatile Runnable checkDispatch;
        volatile OnlineAudioSink sink;
        final TravelGuideService service = new TravelGuideService(new OkHttpClient.Builder().addInterceptor(chain -> {
            remote.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS) || fail) throw new IOException("remote failure");
            } catch (InterruptedException e) { throw new IOException(e); }
            return new Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body(ResponseBody.create("data: {\"choices\":[{\"delta\":{\"content\":\"旅程\"}}]}\n\ndata: [DONE]\n\n",
                            MediaType.get("text/event-stream"))).build();
        }).build(), "", "test", "", "https://example.invalid/guide");

        public Reply prepare(Reply reply, String text, SessionContext ctx, String id, OnlineAudioSink out) {
            sink = out;
            return legacy ? reply : service.prepare(reply, text, ctx, id, out);
        }
        public void admit(SessionContext ctx, String id) {
            assertTrue(legacy);
            checkDispatch.run();
        }
        public void close() { service.close(); }
    }

    @LocalServerPort int port;
    @Autowired VoiceGatewayHandler gateway;
    @Autowired Guide guide;
    final WebSocketSession socket = mock(WebSocketSession.class);
    final ObjectMapper json = new ObjectMapper();
    final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
    final CountDownLatch writing = new CountDownLatch(1);
    final CountDownLatch written = new CountDownLatch(1);
    final HttpClient http = HttpClient.newHttpClient();

    @AfterEach void cleanup() {
        guide.resume.countDown();
        written.countDown();
        http.close();
    }

    JsonNode health(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/" + path));
        if (path.equals("drain")) request.POST(HttpRequest.BodyPublishers.noBody());
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(path.equals("ready") ? 503 : 200, response.statusCode());
        System.out.println(path + " " + response.body());
        return json.readTree(response.body()).get("gatewayDrain");
    }

    void send(String type, Map<String, Object> payload) throws Exception {
        gateway.handleMessage(socket, new TextMessage(json.writeValueAsString(Map.of("type", type, "payload", payload))));
    }

    JsonNode next(String type) throws Exception {
        JsonNode frame;
        do {
            frame = frames.poll(3, TimeUnit.SECONDS);
            assertNotNull(frame, type);
        } while (!frame.path("type").asText().equals(type));
        System.out.println(frame);
        return frame.get("payload");
    }

    void document(String operation) throws Exception {
        assertEquals(operation, next("document_stream").get("operation").asText());
    }

    void settle(int pending) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < end) {
            var status = gateway.drainStatus();
            if (status.get("pendingReceipts").equals(pending) && status.get("slots").equals(0)
                    && (pending == 0 || status.get("producers").equals(0))) return;
            Thread.sleep(5);
        }
        fail(gateway.drainStatus().toString());
    }

    void start() throws Exception {
        when(socket.isOpen()).thenReturn(true);
        doAnswer(call -> {
            var frame = json.readTree(((TextMessage) call.getArgument(0)).getPayload());
            if ("complete".equals(frame.at("/payload/operation").asText())) {
                writing.countDown();
                assertTrue(written.await(8, TimeUnit.SECONDS));
            }
            frames.add(frame);
            return null;
        }).when(socket).sendMessage(any());
        gateway.afterConnectionEstablished(socket);
        send("hello", Map.of("client", "lab", "protocolVersion", "1.2", "capabilities", java.util.List.of("turn_terminal_v1")));
        String session = next("ready").get("sessionId").asText();
        send("text_request", Map.of("sessionId", session, "requestId", "u", "utteranceId", "u", "segmentId", "seg-u",
                "text", "plan", "language", "zh-CN", "inputSource", "text", "contextVersion", 1, "context", Map.of()));
        next("reply");
        settle(0);
        send("travel_start", Map.of("segmentId", "seg-u", "utteranceId", "u"));
    }

    void waiting() throws Exception {
        settle(0);
        var drain = health("drain");
        assertEquals("WAITING", drain.get("state").asText());
        assertEquals(1, drain.get("travelProducers").asInt());
        assertFalse(gateway.drainComplete());
    }

    void safe() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!gateway.drainComplete() && System.nanoTime() < end) Thread.sleep(5);
        assertEquals("SAFE", health("ready").get("state").asText());
        assertTrue(gateway.drainComplete());
    }

    @Test void remoteThenLastReceipt() throws Exception {
        start();
        document("start");
        assertTrue(guide.remote.await(3, TimeUnit.SECONDS));
        waiting();
        guide.resume.countDown();
        document("delta");
        assertTrue(writing.await(2, TimeUnit.SECONDS));
        settle(1);
        var drain = health("ready");
        assertEquals("WAITING", drain.get("state").asText());
        assertEquals(1, drain.get("pendingReceipts").asInt());
        written.countDown();
        document("complete");
        safe();
    }

    void startLegacy() throws Exception {
        guide.legacy = true;
        var snapshot = new CompletableFuture<Map<String, Object>>();
        guide.checkDispatch = () -> snapshot.complete(gateway.drainStatus());
        start();
        assertEquals(1, snapshot.get(2, TimeUnit.SECONDS).get("travelProducers"));
        guide.sink.onDocument("start", "");
    }

    @Test void legacyAsyncDocument() throws Exception {
        startLegacy();
        document("start");
        waiting();
        written.countDown();
        guide.sink.onDocument("delta", "旅程");
        guide.sink.onDocument("complete", "");
        document("delta");
        document("complete");
        safe();
    }
    @Test void remoteFailure() throws Exception {
        guide.fail = true;
        start();
        document("start");
        waiting();
        guide.resume.countDown();
        document("error");
        safe();
    }

    @Test void revokeDoesNotAcknowledgeRunningWorker() throws Exception {
        start();
        document("start");
        assertTrue(guide.remote.await(3, TimeUnit.SECONDS));
        send("cancel_turn", Map.of("segmentId", "seg-u", "reason", "user"));
        waiting();
        guide.resume.countDown();
        safe();
        assertFalse(frames.stream().anyMatch(f -> "document_stream".equals(f.path("type").asText())));
    }

    @Test void gatewayCloseWaitsForActualExitInHealthStatus() throws Exception {
        start();
        document("start");
        assertTrue(guide.remote.await(3, TimeUnit.SECONDS));
        waiting();
        gateway.close();
        verify(socket, timeout(2000)).close(any(CloseStatus.class));
        assertEquals("WAITING", health("ready").get("state").asText());
        assertFalse(gateway.drainComplete());
        guide.resume.countDown();
        safe();
    }

    @Test void legacyRevokeClosesOutput() throws Exception {
        startLegacy();
        document("start");
        waiting();
        send("cancel_turn", Map.of("segmentId", "seg-u", "reason", "user"));
        safe();
    }

    @Test void shutdownClearsNeverStartedGuide() throws Exception {
        // Hold all four workers before submitting the gateway job.
        var busy = new CountDownLatch(4);
        var blocker = new OnlineAudioSink() {
            @Override public void onDocument(String operation, String text) {
                if (!"start".equals(operation)) return;
                busy.countDown();
                try { guide.resume.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
        };
        var context = new SessionContext("aux", "zh-CN", Map.of());
        for (int i = 0; i < 4; i++) {
            guide.service.prepare(marker(), "plan", context, "aux-" + i, blocker);
            guide.service.admit(context, "aux-" + i);
        }
        assertTrue(busy.await(3, TimeUnit.SECONDS));
        start();
        waiting();
        guide.service.close();
        safe();
        assertFalse(frames.stream().anyMatch(f -> "document_stream".equals(f.path("type").asText())));
        assertEquals(1, guide.remote.getCount());
    }

    @Test void rejectedDispatchSendsErrorAndReleases() throws Exception {
        guide.service.close();
        start();
        document("error");
        settle(0);
        health("drain");
        safe();
        assertEquals(1, guide.remote.getCount());
    }

    @Test void timeoutForcesSocketCloseEvenWhenWorkerIgnoresCancellation() throws Exception {
        start();
        document("start");
        assertTrue(guide.remote.await(3, TimeUnit.SECONDS));
        waiting();
        verify(socket, timeout(5000)).close(any(CloseStatus.class));
        var forced = health("ready");
        assertEquals("FORCED", forced.get("state").asText());
        assertEquals(1, forced.get("travelProducers").asInt());
        guide.resume.countDown();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!gateway.drainStatus().get("producers").equals(0) && System.nanoTime() < end) Thread.sleep(5);
        var result = health("ready");
        assertEquals(0, result.get("producers").asInt());
        assertEquals("FORCED", result.get("state").asText());
        assertFalse(gateway.drainComplete());
    }
}
