package com.autovoice.server.ttsserver;

import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.ttsgateway.AliyunTtsProvider;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class TtsInviteConfigTest {
    private static final String URL = "http://127.0.0.1:1/api/telemetry";

    private ApplicationContextRunner context(String url, boolean invited) {
        return new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Map.of("AUTOVOICE_TELEMETRY_URL", url,
                                        "AUTOVOICE_INVITE_ENABLED", String.valueOf(invited)))))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(TtsAppConfig.class)
                .withPropertyValues("autovoice.content-safety.url=", "autovoice.secrets.dashscope-api-key=test");
    }

    @Test
    void inviteRejectsForwardingEnvironment() {
        context(URL, true).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseMessage("Invitation mode requires empty AUTOVOICE_TELEMETRY_URL");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"autovoice.telemetry.url", "autovoice.telemetry-url"})
    void inviteRejectsConfigurationOverrides(String key) {
        context("", true).withPropertyValues(key + "=" + URL).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseMessage("Invitation mode requires empty AUTOVOICE_TELEMETRY_URL");
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void invitedEmptyUrlSynthesizesWithoutForwarding(CapturedOutput output) {
        var calls = new AtomicInteger();
        var client = new OkHttpClient.Builder().eventListener(new EventListener() {
            @Override public void callStart(Call call) {
                calls.incrementAndGet();
            }
        }).build();
        var app = context("", true).withBean("observedClient", OkHttpClient.class, () -> client, def -> def.setPrimary(true));
        app.run(ctx -> {
            var recorder = ctx.getBean(TelemetryRecorder.class);
            assertThat(recorder).isSameAs(NoopTelemetryRecorder.INSTANCE);
            synthesize(recorder);
            assertThat(calls.get()).isZero();
            assertThat(output.getAll()).doesNotContain("telemetry forward");
        });
    }

    @Test
    void legacyForwardingUnauthorizedResponsesDoNotBreakSynthesis() throws Exception {
        try (var gateway = new MockWebServer()) {
            gateway.enqueue(new MockResponse().setResponseCode(401));
            gateway.enqueue(new MockResponse().setResponseCode(401));
            context(gateway.url("/api/telemetry").toString(), false).run(ctx -> {
                var recorder = ctx.getBean(TelemetryRecorder.class);
                assertThat(recorder).isInstanceOf(TtsTelemetryForwarder.class);
                synthesize(recorder);
                for (int i = 0; i < 2; i++) {
                    var request = gateway.takeRequest(5, TimeUnit.SECONDS);
                    assertThat(request).isNotNull();
                    assertThat(request.getPath()).isEqualTo("/api/telemetry/events");
                    assertThat(request.getHeader("Authorization")).isNull();
                    assertThat(request.getHeader("DPoP")).isNull();
                    assertThat(request.getHeader("X-Telemetry-Token")).isNull();
                }
                assertThat(gateway.getRequestCount()).isEqualTo(2);
            });
        }
    }

    private void synthesize(TelemetryRecorder recorder) throws Exception {
        try (var speech = new MockWebServer()) {
            byte[] audio = new byte[364];
            speech.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                @Override public void onMessage(WebSocket ws, String message) {
                    ws.send(ByteString.of(audio));
                    ws.send("{\"header\":{\"event\":\"task-finished\"}}");
                }

                @Override public void onClosing(WebSocket ws, int code, String reason) {
                    ws.close(code, reason);
                }
            }));
            var provider = new AliyunTtsProvider(new OkHttpClient(), "test", speech.url("/").toString(), recorder);
            assertThat(provider.synthesize("test", null, "synthetic").data()).isEqualTo(audio);
            assertThat(speech.getRequestCount()).isOne();
        }
    }
}
