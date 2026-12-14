package com.autovoice.server.nlu;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NluServiceTest {
    @Test void sendsOnlyTranscriptAndDegradesOnFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = new AtomicReference<String>();
        server.createContext("/infer", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = """
                    {"confidence":0.93,"actions":[{"op":"temperature","value":23}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        var service = NluService.rex(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/infer"), 2000);
        try {
            server.start();
            var hit = service.recognize("空调23度").get(3, TimeUnit.SECONDS).orElseThrow();
            assertEquals("{\"text\":\"空调23度\"}", body.get());
            assertEquals("rexuninlu", hit.intent().source());
            assertEquals("apply", hit.intent().intent());
            var candidate = service.candidate("turn-1", "空调23度").join();
            assertEquals(hit.intent().intent(), candidate.hit("turn-1", "空调23度").orElseThrow().intent().intent());
            assertTrue(candidate.hit("turn-2", "空调23度").isEmpty());
        } finally {
            server.stop(0);
        }
        assertTrue(service.recognize("空调23度").get(3, TimeUnit.SECONDS).isEmpty());
        assertEquals(new com.autovoice.server.contracts.SemanticCandidate.Error(
                com.autovoice.server.contracts.SemanticCandidate.Code.unavailable),
                service.candidate("turn-2", "空调23度").join().result());
        assertInstanceOf(com.autovoice.server.contracts.SemanticCandidate.Miss.class,
                NluService.NONE.candidate("turn-2", "天气").join().result());
    }
}
