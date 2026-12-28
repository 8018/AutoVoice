package com.autovoice.server.nlu;

import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SemanticCandidate.Code;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NluServiceTest {
    private static NluService client(HttpServer server, long timeout) {
        return NluService.rex(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/infer"), timeout);
    }

    @Test void sharedBoundariesCheckTranscriptAndClassifyBrokenUpstreamSeparately() throws Exception {
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var request = new AtomicReference<String>();
        var reply = new AtomicReference<String>();
        server.createContext("/infer", exchange -> {
            request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var bytes = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var service = client(server, 3000);
            var cases = mapper.readTree(getClass().getResource("/climate-boundaries.json"));
            assertFalse(cases.isEmpty());
            for (var row : cases) {
                var text = row.at("/request/text").asText();
                if (row.has("length")) assertEquals(row.get("length").asInt(), text.length());
                request.set(null);
                var response = row.get("response");
                reply.set(response.toString());
                var result = service.candidate("t", text).get(4, TimeUnit.SECONDS).result();
                if (row.path("skip").asBoolean()) {
                    assertNull(request.get());
                    assertInstanceOf(SemanticCandidate.Miss.class, result);
                    continue;
                }
                assertEquals(row.get("request"), mapper.readTree(request.get()));
                if (response.isEmpty()) assertInstanceOf(SemanticCandidate.Miss.class, result);
                else {
                    var action = assertInstanceOf(SemanticCandidate.Action.class, result);
                    assertEquals(response.get("actions"),
                            mapper.readTree((String) action.intent().slots().get("actions").value()));
                }
                if (row.has("invalidResponse") || row.has("malformedResponse")) {
                    reply.set(row.has("invalidResponse") ? row.get("invalidResponse").toString()
                            : row.get("malformedResponse").asText());
                    assertEquals(new SemanticCandidate.Error(Code.invalid_result),
                            service.candidate("t", text).join().result(), row.get("name").asText());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test void cancellationReleasesBothInFlightRequestsBeforeResponse() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pending = new CountDownLatch(2);
        var replacements = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(workers);
            server.createContext("/infer", exchange -> {
                if (pending.getCount() > 0) {
                    pending.countDown();
                    try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                } else {
                    replacements.countDown();
                    try { replacements.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                exchange.sendResponseHeaders(200, 2);
                try (var out = exchange.getResponseBody()) { out.write("{}".getBytes(StandardCharsets.UTF_8)); }
            });
            server.start();
            try {
                var service = client(server, 10000);
                var first = service.recognize("一");
                var second = service.validated("t", "二");
                assertTrue(pending.await(3, TimeUnit.SECONDS));
                assertEquals(new SemanticCandidate.Error(Code.unavailable),
                        service.candidate("t", "三").get(1, TimeUnit.SECONDS).result());
                assertTrue(first.cancel(true));
                assertTrue(second.cancel(true));
                var fourth = service.candidate("t", "四");
                var fifth = service.candidate("t", "五");
                assertTrue(replacements.await(3, TimeUnit.SECONDS));
                assertInstanceOf(SemanticCandidate.Miss.class, fourth.join().result());
                assertInstanceOf(SemanticCandidate.Miss.class, fifth.join().result());
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    @Test void timeoutReleasesCapacityAfterEachAttempt() throws Exception {
        checkTimeout(false);
        checkTimeout(true);
    }

    private static void checkTimeout(boolean sendHeaders) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new CountDownLatch(1);
        server.createContext("/infer", exchange -> {
            if (sendHeaders) exchange.sendResponseHeaders(200, 2);
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        server.start();
        try {
            var service = client(server, 250);
            for (int i = 0; i < 3; i++)
                assertEquals(new SemanticCandidate.Error(Code.timeout),
                        service.candidate("t", "等待").get(3, TimeUnit.SECONDS).result());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test void navigationAnswersBypassUnrelatedNluOnlyOnThisFocusedTurn() {
        var turn = com.autovoice.server.businesscatalog.BusinessTurn.parse(java.util.Map.of(
                "turnId", "t", "focus", "navigation", "history", java.util.List.of(),
                "domains", java.util.Map.of("navigation", java.util.Map.of(
                        "status", "ACTIVE", "expectation", "DETAILS"))), "t");
        var calls = new java.util.ArrayList<String>();
        NluService service = text -> { calls.add(text); return NluService.NONE.recognize(text); };
        for (var text : java.util.List.of("第二个", "选最后一个", "确认", "继续修改", "不对，是第一个"))
            assertTrue(service.validated("t", text, turn).join().isEmpty());
        service.validated("t", "空调调到二十二度", turn).join();
        service.validated("t", "结束导航", turn).join();
        service.validated("t", "第二个", null).join();
        service.validated("other", "确认", turn).join();
        assertEquals(java.util.List.of("空调调到二十二度", "结束导航", "第二个", "确认"), calls);
    }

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
