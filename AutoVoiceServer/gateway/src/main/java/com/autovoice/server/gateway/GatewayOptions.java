package com.autovoice.server.gateway;

import com.autovoice.server.contracts.BusinessDialogue;
import com.autovoice.server.contracts.ConnectionQuota;
import com.autovoice.server.contracts.NavigationRoutePreview;
import com.autovoice.server.contracts.NavigationTurns;
import com.autovoice.server.contracts.RealtimeChatProvider;
import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;

import java.util.Map;
import com.autovoice.server.contracts.invite.VoiceAccess;

/**
 * {@link VoiceGatewayHandler} 的不可变配置对象，用于替代多层重载的 19 参构造器。
 */
public record GatewayOptions(
        long safetyTimeoutMs,
        long asrFailWaitMs,
        long nluGraceMs,
        boolean authEnabled,
        Map<String, String> authDevices,
        int maxConnections,
        int maxAudioBytes,
        TelemetryRecorder recorder,
        ConnectionQuota connectionQuota,
        long helloDeadlineMs,
        long drainTimeoutMs,
        long downlinkBudgetBytes,
        NavigationRoutePreview routePreview,
        BusinessDialogue businessDialogue,
        boolean newsEnabled,
        boolean turnTerminalEnabled,
        NavigationTurns navigationTurns,
        RealtimeChatProvider realtimeChatProvider,
        VoiceAccess voiceAccess
) {
    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private long safetyTimeoutMs = VoiceGatewayHandler.DEFAULT_SAFETY_TIMEOUT_MS;
        private long asrFailWaitMs = VoiceGatewayHandler.DEFAULT_ASR_FAIL_WAIT_MS;
        private long nluGraceMs = VoiceGatewayHandler.DEFAULT_NLU_GRACE_MS;
        private boolean authEnabled = false;
        private Map<String, String> authDevices = Map.of();
        private int maxConnections = VoiceGatewayHandler.DEFAULT_MAX_CONNECTIONS;
        private int maxAudioBytes = VoiceGatewayHandler.DEFAULT_MAX_AUDIO_BYTES;
        private TelemetryRecorder recorder = NoopTelemetryRecorder.INSTANCE;
        private NavigationTurns navigationTurns;
        private ConnectionQuota connectionQuota = new ConnectionQuota(VoiceGatewayHandler.DEFAULT_PER_DEVICE_CONNECTIONS);
        private long helloDeadlineMs = VoiceGatewayHandler.DEFAULT_HELLO_DEADLINE_MS;
        private long drainTimeoutMs = VoiceGatewayHandler.DEFAULT_DRAIN_TIMEOUT_MS;
        private long downlinkBudgetBytes = VoiceGatewayHandler.DEFAULT_DOWNLINK_BUDGET_BYTES;
        private NavigationRoutePreview routePreview = null;
        private boolean turnTerminalEnabled;
        public Builder turnTerminalEnabled(boolean value) { turnTerminalEnabled = value; return this; }
        private boolean newsEnabled = Boolean.parseBoolean(System.getenv("NEWS_STREAM_ENABLED"));
        public Builder newsEnabled(boolean value) { newsEnabled = value; return this; }
        private RealtimeChatProvider realtimeChatProvider;
        private VoiceAccess voiceAccess;

        public Builder voiceAccess(VoiceAccess access) {
            voiceAccess = java.util.Objects.requireNonNull(access);
            return this;
        }
        private BusinessDialogue businessDialogue = BusinessDialogue.NONE;

        public Builder safetyTimeoutMs(long v) { this.safetyTimeoutMs = v; return this; }
        public Builder asrFailWaitMs(long v) { this.asrFailWaitMs = v; return this; }
        public Builder nluGraceMs(long v) { this.nluGraceMs = v; return this; }
        public Builder authEnabled(boolean v) { this.authEnabled = v; return this; }
        public Builder authDevices(Map<String, String> v) { this.authDevices = v == null ? Map.of() : v; return this; }
        public Builder maxConnections(int v) { this.maxConnections = v; return this; }
        public Builder maxAudioBytes(int v) { this.maxAudioBytes = v; return this; }
        public Builder recorder(TelemetryRecorder v) { this.recorder = v == null ? NoopTelemetryRecorder.INSTANCE : v; return this; }
        public Builder connectionQuota(ConnectionQuota v) { this.connectionQuota = v; return this; }
        public Builder helloDeadlineMs(long v) { this.helloDeadlineMs = v; return this; }
        public Builder drainTimeoutMs(long v) { this.drainTimeoutMs = v; return this; }
        public Builder downlinkBudgetBytes(long v) { this.downlinkBudgetBytes = v; return this; }
        public Builder routePreview(NavigationRoutePreview v) { this.routePreview = v; return this; }
        public Builder navigationTurns(NavigationTurns v) { this.navigationTurns = v; return this; }
        public Builder businessDialogue(BusinessDialogue v) { this.businessDialogue = v == null ? BusinessDialogue.NONE : v; return this; }

        /** Optional standalone chat channel. Null leaves legacy provider selection unchanged. */
        public Builder realtimeChatProvider(RealtimeChatProvider provider) {
            this.realtimeChatProvider = provider;
            return this;
        }

        public GatewayOptions build() {
            return new GatewayOptions(
                    safetyTimeoutMs, asrFailWaitMs, nluGraceMs,
                    authEnabled, authDevices, maxConnections, maxAudioBytes,
                    recorder, connectionQuota,
                    helloDeadlineMs, drainTimeoutMs, downlinkBudgetBytes,
                    routePreview, businessDialogue, newsEnabled, turnTerminalEnabled, navigationTurns,
                    realtimeChatProvider, voiceAccess);
        }
    }
}
