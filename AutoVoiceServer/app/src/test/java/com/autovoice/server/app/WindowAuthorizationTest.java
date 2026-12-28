package com.autovoice.server.app;

import com.autovoice.server.arbitration.RaceArbiter;
import com.autovoice.server.agentloop.ModelToolPolicy;
import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.businesscatalog.BusinessTurn;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.gateway.SegmentPipeline;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import com.autovoice.server.speechqwenomni.BusinessSpeechDelegate;
import com.autovoice.server.speechqwenomni.HybridBusinessChatSpeechProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WindowAuthorizationTest {
    @Test void toolProjectionCannotReinstallARevokedToolEvenForAnExplicitCommand() throws Exception {
        var projection = new ModelToolPolicy() {
            public List<FunctionTool> visible(List<FunctionTool> tools, SessionContext context) {
                return DeepSeekLlmProvider.defaultTools();
            }
        };
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setBody("""
                    {"choices":[{"message":{"content":"请再说一次"}}]}
                    """));
            try (var model = new DeepSeekLlmProvider(projection, new GatewayModelTransport(new OkHttpClient()),
                    "test", server.url("/chat").toString(), NoopTelemetryRecorder.INSTANCE, List::of, 5000,
                    (name, args) -> { throw new AssertionError("revoked tool executed"); }, null)) {
                var context = new SessionContext("driver", "zh-CN", Map.of());
                var result = model.chat("开窗", context, "revoked").get(3, TimeUnit.SECONDS);
                assertNull(result.intent());
                var request = new ObjectMapper().readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
                assertFalse(request.path("tools").toString().contains("car_control"));
                assertTrue(request.at("/messages/0/content").asText().contains("本轮未授权"));
            }
        }
    }

    @Test void sameToolResponseAcrossBothBackendsNeedsMatchingCurrentFinalDespiteNluTimeout() throws Exception {
        var recorder = NoopTelemetryRecorder.INSTANCE;
        var json = new ObjectMapper();
        try (var server = new MockWebServer(); var timer = Executors.newSingleThreadScheduledExecutor()) {
            server.start();
            try (var model = new DeepSeekLlmProvider(new GatewayModelTransport(new OkHttpClient()), "test",
                    server.url("/chat").toString(), recorder)) {
                for (var text : List.of("小麦小麦，打开车窗。", "你好麦麦，请把车窗关上！", "打开空调。", "开窗", "不要开窗", "“开窗”", "关窗")) {
                    AsrProvider asr = (pcm, ctx) -> text;
                    var classic = new ClassicOnlineSpeechProvider(asr, model);
                    try (var hybrid = new HybridBusinessChatSpeechProvider(asr,
                            BusinessSpeechDelegate.bind(classic, classic::completeBusinessText), null)) {
                        for (var backend : List.of(classic, hybrid)) {
                            String id = backend == classic ? "classic-current" : "omni-current";
                            var turn = BusinessTurn.parse(Map.of("turnId", id, "domains", Map.of(),
                                    "history", List.of(Map.of("user", "打开车窗", "assistant", "车窗已打开"))), id);
                            var context = new SessionContext("driver", "zh-CN", Map.of(BusinessTurn.FIELD, turn));
                            String action = text.contains("关上") ? "power_off" : "power_on";
                            server.enqueue(new MockResponse().setBody("""
                                    {"choices":[{"message":{"tool_calls":[{"id":"w","type":"function","function":{
                                    "name":"car_control","arguments":"{\\"domain\\":\\"window\\",\\"action\\":\\"%s\\"}"}}]}}]}
                                    """.formatted(action)));
                            var pipeline = new SegmentPipeline(backend, new RaceArbiter(5000, 20, timer, e -> {}),
                                    (turnId, input, turnContext) -> new CompletableFuture<>(), e -> {}, recorder);
                            var result = pipeline.handleSegment(new byte[]{0, 0}, context, id);
                            var request = json.readTree(server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
                            assertTrue(request.at("/messages/1/content").asText().contains("打开车窗"));
                            assertEquals(text, request.at("/messages/2/content").asText());
                            boolean requested = text.contains("车窗") || "开窗".equals(text) || "关窗".equals(text);
                            boolean allowed = requested && !"关窗".equals(text);
                            assertEquals(requested, request.path("tools").toString().contains("car_control"), text);
                            if (allowed) {
                                assertEquals("window", result.intent().domain());
                                assertEquals(action, result.intent().intent());
                                assertEquals(text, result.asrText());
                            } else {
                                assertNull(result.intent());
                                assertFalse(result.speakText().contains("车窗"));
                            }
                        }
                    }
                }
            }
        }
    }
}
