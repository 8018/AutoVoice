package com.autovoice.server.app.telemetry;

import com.autovoice.server.telemetry.TelemetryProperties;
import com.autovoice.server.telemetry.TelemetryService;
import com.autovoice.server.telemetry.UploadFixture;

import com.autovoice.server.app.GatewayModelTransport;

import com.autovoice.server.businesscatalog.speech.OperationSink;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.invite.InviteRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.speechclassic.ClassicOnlineSpeechProvider;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InviteModelStorageTest {
    private static OperationSink sink(DeviceIdentity id) {
        var authority = new OperationSink.Authority() {
            public void accept(Runnable cancel) {}
            public boolean active() { return true; }
            public boolean commit(Runnable change) { change.run(); return true; }
            public boolean prepareTravel(OperationSink.Travel operation, Runnable register) { return false; }
            public TelemetryRecorder scopeRecorder(TelemetryRecorder downstream) {
                return InviteRecorder.bind(downstream, id);
            }
        };
        return OperationSink.documents((OperationSink) () -> authority);
    }

    @Test void concurrentModelAndLateFailureJoinOnlyOriginalDeviceRound(@TempDir Path dir) throws Exception {
        var props = new TelemetryProperties(true, dir.resolve("round.db").toString(),
                dir.resolve("audio").toString(), 7, "", "");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var db = new TelemetryService(props, System::currentTimeMillis);
             var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getBody().readUtf8().contains("markerOld")) {
                        entered.countDown();
                        if (!release.await(15, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(504);
                        return new MockResponse().setResponseCode(429).setBody("markerError");
                    }
                    return new MockResponse().setBody("""
                            {"choices":[{"message":{"role":"assistant","content":"markerReply"}}]}
                            """);
                }
            });
            http.start();
            try (var provider = new DeepSeekLlmProvider(new GatewayModelTransport(new OkHttpClient()), "fake",
                    http.url("/chat").toString(), InviteRecorder.requireIdentity(db))) {
                var classic = new ClassicOnlineSpeechProvider((pcm, context) -> "markerVoice", provider);
                var ctx = new SessionContext("session", "zh", Map.of());
                var old = new DeviceIdentity("a","first",1,"test");
                var other = new DeviceIdentity("b","second",1,"test");
                var replacement = new DeviceIdentity("a","third",2,"test");
                var owners = List.of(old, other, replacement);
                for (var id : owners) {
                    long now = System.currentTimeMillis();
                    db.recordDeviceRound(UploadFixture.bind(id, new TelemetryService.DeviceRoundPayload(
                            "same", "session", id.deviceId(), "client", now, now,
                            List.of(new TelemetryEvent("vad", now, "info", Map.of())))));
                    OperationSink.stages(sink(id)).scopeRecorder(db).record("same", "cloud", "info", Map.of());
                }
                var delayed = classic.processText("markerOld", ctx, "same", sink(old));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    classic.process(new byte[]{0,0}, ctx, "same", sink(other),
                            com.autovoice.server.contracts.OnlineAsrSink.NOOP).get(5, TimeUnit.SECONDS);
                    classic.processText("markerNew", ctx, "same", sink(replacement)).get(5, TimeUnit.SECONDS);
                    provider.chat("markerAnonymous", ctx, "orphan").get(5, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
                assertThrows(ExecutionException.class, () -> delayed.get(5, TimeUnit.SECONDS));
                assertEquals(4, http.getRequestCount());
                assertNull(db.queryRound("same"));
                assertNull(db.queryRound("orphan"));
                for (var id : owners) {
                    var key = id.telemetryId("same");
                    var detail = db.queryRound(key);
                    assertEquals(id.deviceId(), detail.deviceId());
                    assertFalse(detail.toString().contains("marker"));
                    var stages = detail.events().stream().map(TelemetryEvent::stage).toList();
                    assertTrue(stages.containsAll(List.of("cloud", "vad", "llm_phase", "llm")));
                    assertEquals(1, java.util.Collections.frequency(stages, "llm"));
                    for (var event : detail.events()) {
                        assertEquals(id.memberId(), event.payload().get("memberId"));
                        assertEquals(id.deviceId(), event.payload().get("deviceId"));
                        assertEquals(key, event.payload().get("recordId"));
                        if ("llm".equals(event.stage()))
                            assertEquals(id.equals(old) ? "error" : "info", event.level());
                    }
                }
            }
        }
    }
}
