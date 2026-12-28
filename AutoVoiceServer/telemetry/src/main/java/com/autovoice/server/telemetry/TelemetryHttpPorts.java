package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.telemetry.TelemetryV2QueryService.Filter;
import com.autovoice.server.telemetry.TelemetryV2QueryService.TurnsQuery;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** HTTP handlers have no flush, retention, publisher replacement or shutdown operations. */
final class TelemetryHttpPorts {
    private TelemetryHttpPorts() {}

    interface Ingest {
        boolean submit(TelemetryEnvelopeV2 envelope);
    }

    interface Queries {
        Map<String, Object> overview(Filter filter, boolean comparePrev);
        Map<String, Object> trends(Filter filter, String granularity);
        Map<String, Object> turns(TurnsQuery query, boolean rawAuthorized);
        Map<String, Object> detail(String turnId, boolean includeRaw, boolean rawAuthorized);
        Map<String, Object> navigation(Filter filter);
        Map<String, Object> compare(long from, long to, String leftSpec, String rightSpec);
        List<Map<String, Object>> recentLiveTurns(String device, String flavor);
    }

    // The legacy controller serves both uploads and reads, including audited audio access.
    interface Legacy {
        void recordDeviceRound(TelemetryService.DeviceRoundPayload payload);
        void record(String utteranceId, TelemetryEvent event);
        void saveAudio(String utteranceId, byte[] pcm, String deviceId);
        void openDiagnosticAudio(String deviceId, long durationMs);
        void closeDiagnosticAudio(String deviceId);
        void auditAudio(String action, String deviceId, String turnId, String actorRole, String remoteAddr);
        Set<String> diagnosticAudioDevices();
        Optional<byte[]> readAudio(String fileName);
        List<RoundSummary> queryRounds(String device, long fromMs, long toMs);
        NavigationStatistics queryNavigationStatistics(String device, long fromMs, long toMs);
        RoundDetail queryRound(String utteranceId);
        void addListener(Consumer<RoundSummary> listener);
        void removeListener(Consumer<RoundSummary> listener);
    }
}
