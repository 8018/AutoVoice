package com.autovoice.server.app.health;

import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "autovoice.gateway.drain-timeout-ms=2000",
        "autovoice.telemetry.db-path=${java.io.tmpdir}/av-drain-${random.uuid}.db",
        "autovoice.telemetry.audio-dir=${java.io.tmpdir}/av-drain-${random.uuid}-audio"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class GatewayHealthDrainTest {
    @LocalServerPort int port;
    @Autowired VoiceGatewayHandler gateway;
    private final HttpClient client = HttpClient.newHttpClient();

    private JsonNode health(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health/" + path));
        if (path.equals("drain")) request.POST(HttpRequest.BodyPublishers.noBody());
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(path.equals("ready") ? 503 : 200, response.statusCode());
        var body = new ObjectMapper().readTree(response.body());
        System.out.println(path + " " + body);
        if (path.equals("live")) return body;
        assertTrue(body.get("draining").asBoolean());
        assertTrue(body.has("inFlight"));
        return body.get("gatewayDrain");
    }

    @Test void releaseLastWrite() throws Exception { exercise(false); }
    @Test void deadlineClosesSocketAndKeepsForcedOutcome() throws Exception { exercise(true); }

    private void exercise(boolean force) throws Exception {
        var socket = mock(WebSocketSession.class);
        when(socket.isOpen()).thenReturn(true);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sent = new LinkedBlockingQueue<String>();
        doAnswer(call -> {
            writing.countDown();
            assertTrue(release.await(8, TimeUnit.SECONDS));
            sent.add(((TextMessage) call.getArgument(0)).getPayload());
            return null;
        }).when(socket).sendMessage(any());
        health("live");
        gateway.afterConnectionEstablished(socket);
        gateway.handleMessage(socket, new TextMessage("{"));
        try {
            assertTrue(writing.await(3, TimeUnit.SECONDS));
            var waiting = health("drain");
            assertEquals("WAITING", waiting.get("state").asText());
            assertEquals(1, waiting.get("pendingReceipts").asInt());
            var rejected = mock(WebSocketSession.class);
            when(rejected.isOpen()).thenReturn(true);
            gateway.afterConnectionEstablished(rejected);
            verify(rejected).close(any(CloseStatus.class));
            assertFalse(gateway.drainComplete());
            if (force) {
                verify(socket, timeout(5000)).close(any(CloseStatus.class));
                assertEquals("FORCED", health("ready").get("state").asText());
            }
        } finally { release.countDown(); }
        assertTrue(sent.poll(3, TimeUnit.SECONDS).contains("error"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!gateway.drainStatus().get("pendingReceipts").equals(0) && System.nanoTime() < end)
            Thread.onSpinWait();
        var result = health("ready");
        assertEquals(force ? "FORCED" : "SAFE", result.get("state").asText());
        assertEquals(1, result.get("receipts").get(force ? "FAILED" : "WRITTEN").asInt());
        assertEquals(!force, gateway.drainComplete());
    }
}
