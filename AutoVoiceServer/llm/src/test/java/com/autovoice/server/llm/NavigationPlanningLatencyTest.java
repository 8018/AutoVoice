package com.autovoice.server.llm;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.contracts.tools.FunctionTool;

import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.telemetry.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class NavigationPlanningLatencyTest {
    private static final SessionContext CONTEXT = new SessionContext("public-test", "zh", Map.of());

    @Test void resolverWithoutNegotiationIsReadOnlyAndMeasuresPhasesWithoutContent() throws Exception {
        var events = new CopyOnWriteArrayList<TelemetryEvent>();
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("""
                {"choices":[{"message":{"tool_calls":[{"id":"r","type":"function","function":{
                "name":"resolve_navigation","arguments":"{\"destinations\":[\"北京南站\",\"北京西站\"]}"}}]}}]}
                """.replace("{\"destinations\":[\"北京南站\",\"北京西站\"]}", "{\\\"destinations\\\":[\\\"北京南站\\\",\\\"北京西站\\\"]}")));
            ToolProvider tools = () -> List.of(
                new FunctionTool("resolve_navigation", "resolve", "{}", ToolExecutionTraits.INDEPENDENT_QUERY),
                new FunctionTool("navigate", "navigate", "{}"));
            try (var provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test", server.url("/").toString(),
                    (id, event) -> events.add(event), tools, 3000, (name, args) -> """
                    {"destinations":[
                    {"query":"北京南站","candidates":[{"poiname":"北京南站","lat":39.865,"lon":116.379}]},
                    {"query":"北京西站","candidates":[{"poiname":"北京西站","lat":39.895,"lon":116.322}]}]}
                    """, null)) {
                var reply = provider.chat("先去北京南站，再去北京西站", CONTEXT, "trip").get(4, TimeUnit.SECONDS);
                assertNull(reply.intent());
                assertEquals(1, server.getRequestCount());
                assertTrue(events.stream().anyMatch(e -> e.stage().equals("navigation_arguments") && "model".equals(e.payload().get("phase"))));
                var request = new ObjectMapper().readTree(server.takeRequest().getBody().readUtf8());
                assertFalse(request.path("tools").toString().contains("\"name\":\"navigate\""),
                        "candidate phase must not offer a conflicting terminal navigation tool");
                assertFalse(request.path("messages").get(0).path("content").asText().contains("先取得坐标再调用 navigate"));
                for (String phase : List.of("queue", "model", "tool")) {
                    var event = events.stream().filter(e -> e.stage().equals("llm_phase") && phase.equals(e.payload().get("phase"))).findFirst().orElseThrow();
                    assertTrue(((Number) event.payload().get("durationMs")).longValue() >= 0);
                    assertFalse(event.payload().toString().contains("北京"));
                    assertFalse(event.payload().containsKey("arguments"));
                }
            }
        }
    }

    @Test void queuedRequestExpiresBeforeItCanStartHttpWork() throws Exception {
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        try (var server = new MockWebServer(); var provider = new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new TestModelTransport(new OkHttpClient()), "test",
                server.url("/").toString(), NoopTelemetryRecorder.INSTANCE, List::of, 300, null, () -> {
                    entered.countDown();
                    // Deliberately uncooperative dependency: deadline must settle the caller anyway.
                    while (release.getCount() > 0) { try { release.await(); } catch (InterruptedException ignored) {} }
                    return "test";
                })) {
            try {
                for (int i = 0; i < 4; i++) provider.chat("public", CONTEXT, "busy-" + i);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                var queued = provider.chat("public", CONTEXT, "queued");
                var callbackEntered = new CountDownLatch(1);
                var callbackRelease = new CountDownLatch(1);
                queued.whenComplete((reply, error) -> {
                    callbackEntered.countDown();
                    try { callbackRelease.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                });
                var next = provider.chat("public", CONTEXT, "next-queued");
                try {
                    assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
                    var failure = assertThrows(ExecutionException.class, () -> next.get(1, TimeUnit.SECONDS));
                    assertInstanceOf(TimeoutException.class, failure.getCause());
                    assertEquals(0, server.getRequestCount());
                } finally { callbackRelease.countDown(); }
                release.countDown();
                server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"fresh\"}}]}"));
                assertEquals("fresh", provider.chat("fresh", CONTEXT, "fresh").get(2, TimeUnit.SECONDS).text());
                assertEquals(1, server.getRequestCount(), "expired requests never start HTTP after workers are released");
            } finally { release.countDown(); }
        }
    }
}
