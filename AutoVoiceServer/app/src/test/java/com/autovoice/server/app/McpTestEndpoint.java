package com.autovoice.server.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Record a session DELETE only after sending the response and closing its exchange. */
final class McpTestEndpoint implements AutoCloseable {
    interface Handler {
        void handle(HttpExchange exchange, JsonNode body) throws IOException, InterruptedException;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpServer server;
    private final List<String> deletes = new CopyOnWriteArrayList<>();

    McpTestEndpoint(Set<String> paths, Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A blocked date call must not prevent independent weather requests from reaching the fixture.
        server.setExecutor(Thread::startVirtualThread);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            if (!paths.contains(path)) {
                try (exchange) {
                    exchange.sendResponseHeaders(404, -1);
                }
                return;
            }
            if ("DELETE".equals(exchange.getRequestMethod())) {
                String session = exchange.getRequestHeaders().getFirst("MCP-Session-Id");
                try (exchange) {
                    exchange.sendResponseHeaders(200, -1);
                }
                deletes.add(path + ":" + session);
                return;
            }
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                try {
                    handler.handle(exchange, JSON.readTree(exchange.getRequestBody()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        server.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    static void reply(HttpExchange exchange, String session, JsonNode body, Object result) throws IOException {
        byte[] data = JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", body.path("id"), "result", result));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (session != null) exchange.getResponseHeaders().set("MCP-Session-Id", session);
        exchange.sendResponseHeaders(200, data.length);
        exchange.getResponseBody().write(data);
    }

    void awaitDeletes(String... expected) {
        await().alias("MCP session DELETE before shutdown").atMost(3, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(List.of(expected), deletes.stream().sorted().toList()));
    }

    @Override public void close() {
        server.stop(0);
    }
}
