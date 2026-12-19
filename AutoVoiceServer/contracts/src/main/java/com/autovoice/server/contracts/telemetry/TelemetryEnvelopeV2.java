package com.autovoice.server.contracts.telemetry;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Batch ingest envelope for {@code POST /api/v2/telemetry/ingest}. */
public record TelemetryEnvelopeV2(
        @JsonProperty("schemaVersion") Integer schemaVersion,
        @JsonProperty("deviceId") String deviceId,
        @JsonProperty("deviceModel") String deviceModel,
        @JsonProperty("appFlavor") String appFlavor,
        @JsonProperty("appVersion") String appVersion,
        @JsonProperty("configVersion") String configVersion,
        @JsonProperty("networkType") String networkType,
        @JsonProperty("clientHealth") ClientHealth clientHealth,
        @JsonProperty("events") List<TelemetryEventV2> events) {

    public record ClientHealth(
            @JsonProperty("seqStart") Long seqStart,
            @JsonProperty("seqEnd") Long seqEnd,
            @JsonProperty("droppedJson") Long droppedJson,
            @JsonProperty("droppedAudio") Long droppedAudio,
            @JsonProperty("bufferedRounds") Long bufferedRounds) {
        @JsonCreator
        public ClientHealth {
            seqStart = seqStart == null ? 0L : Math.max(0L, seqStart);
            seqEnd = seqEnd == null ? seqStart : Math.max(seqStart, seqEnd);
            droppedJson = droppedJson == null ? 0L : Math.max(0L, droppedJson);
            droppedAudio = droppedAudio == null ? 0L : Math.max(0L, droppedAudio);
            bufferedRounds = bufferedRounds == null ? 0L : Math.max(0L, bufferedRounds);
        }
    }

    @JsonCreator
    public TelemetryEnvelopeV2 {
        schemaVersion = schemaVersion == null ? 2 : schemaVersion;
        deviceId = deviceId == null ? "" : deviceId;
        deviceModel = deviceModel == null ? "" : deviceModel;
        appFlavor = TelemetrySchemaV2.normalizeFlavor(appFlavor);
        appVersion = appVersion == null ? "" : appVersion;
        configVersion = configVersion == null ? "" : configVersion;
        networkType = networkType == null || networkType.isBlank() ? "unknown" : networkType;
        events = events == null ? List.of() : List.copyOf(events);
    }

    /** Constructor kept for callers that do not send networkType yet. */
    public TelemetryEnvelopeV2(Integer schemaVersion, String deviceId, String deviceModel,
                               String appFlavor, String appVersion, String configVersion,
                               ClientHealth clientHealth, List<TelemetryEventV2> events) {
        this(schemaVersion, deviceId, deviceModel, appFlavor, appVersion, configVersion,
                "unknown", clientHealth, events);
    }
}
