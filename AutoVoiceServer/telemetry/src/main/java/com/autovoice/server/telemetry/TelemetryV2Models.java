package com.autovoice.server.telemetry;

/**
 * Immutable row models shared by the Telemetry 2.0 write engine (store, reducer, rollup
 * updater and batch pipeline) and its tests. Component order follows the SQLite DDL in
 * {@code docs/telemetry-v2/02-architecture-implementation-acceptance.md} §1.4; the four
 * extra raw-event metadata columns from the implementation contract §8 are included.
 */
public final class TelemetryV2Models {

    private TelemetryV2Models() {
    }

    /** One row of {@code v2_raw_events}. {@code id == 0} means not persisted yet. */
    public record RawEventRow(
            long id,
            String eventUid,
            String turnId,
            String sessionId,
            String deviceId,
            String deviceModel,
            String appFlavor,
            String appVersion,
            String configVersion,
            String spanId,
            String parentSpanId,
            String emitter,
            String stage,
            String phase,
            long eventEpochMs,
            Long deviceMonoMs,
            Long durationMs,
            String level,
            String result,
            String reason,
            String domain,
            String operationId,
            String payloadJson,
            long receivedMs) {

        public RawEventRow {
            eventUid = nullToEmpty(eventUid);
            sessionId = nullToEmpty(sessionId);
            deviceId = nullToEmpty(deviceId);
            deviceModel = nullToEmpty(deviceModel);
            appFlavor = normalizeFlavorForStorage(appFlavor);
            appVersion = nullToEmpty(appVersion);
            configVersion = nullToEmpty(configVersion);
            emitter = nullToEmpty(emitter);
            phase = blankToDefault(phase, "point");
            level = blankToDefault(level, "info");
        }

        public RawEventRow withId(long newId) {
            return new RawEventRow(newId, eventUid, turnId, sessionId, deviceId, deviceModel,
                    appFlavor, appVersion, configVersion, spanId, parentSpanId, emitter, stage,
                    phase, eventEpochMs, deviceMonoMs, durationMs, level, result, reason, domain,
                    operationId, payloadJson, receivedMs);
        }

        public boolean hasTurnId() {
            return turnId != null && !turnId.isBlank();
        }
    }

    /**
     * One row of {@code v2_turn_facts}. All state/metric columns are always present;
     * {@code endEpochMs}, the nine latency columns, {@code clockSkewMs} and the transcript /
     * audio fields are nullable. Boolean flags are stored as SQLite integers 0/1.
     */
    public record TurnFact(
            String turnId,
            String sessionId,
            String deviceId,
            String deviceModel,
            String appFlavor,
            String appVersion,
            String configVersion,
            String entryType,
            String domain,
            String operationId,
            long startEpochMs,
            Long endEpochMs,
            long bucket5m,
            String arbiterState,
            String executionState,
            String playbackState,
            String primaryFailure,
            String finalRoute,
            String cloudRoute,
            String ttsCacheState,
            String bargeInType,
            Long ttfrMs,
            Long ttfaMs,
            Long localNluMs,
            Long cloudAsrMs,
            Long llmTotalMs,
            Long llmTtftMs,
            Long arbiterWaitMs,
            Long ttsSynthMs,
            Long ttsStartupMs,
            String latencyState,
            boolean hasLateEvent,
            boolean hasBadPayload,
            boolean hasConflict,
            Long clockSkewMs,
            String asrCloud,
            String asrLocal,
            String replyText,
            String audioPath,
            long revision,
            long createdMs,
            long updatedMs) {

        /** Backward-compatible 41-argument constructor without replyText. */
        public TurnFact(
                String turnId, String sessionId, String deviceId, String deviceModel,
                String appFlavor, String appVersion, String configVersion, String entryType,
                String domain, String operationId, long startEpochMs, Long endEpochMs,
                long bucket5m, String arbiterState, String executionState, String playbackState,
                String primaryFailure, String finalRoute, String cloudRoute, String ttsCacheState,
                String bargeInType, Long ttfrMs, Long ttfaMs, Long localNluMs, Long cloudAsrMs,
                Long llmTotalMs, Long llmTtftMs, Long arbiterWaitMs, Long ttsSynthMs,
                Long ttsStartupMs, String latencyState, boolean hasLateEvent, boolean hasBadPayload,
                boolean hasConflict, Long clockSkewMs, String asrCloud, String asrLocal,
                String audioPath, long revision, long createdMs, long updatedMs) {
            this(turnId, sessionId, deviceId, deviceModel, appFlavor, appVersion, configVersion,
                    entryType, domain, operationId, startEpochMs, endEpochMs, bucket5m,
                    arbiterState, executionState, playbackState, primaryFailure, finalRoute,
                    cloudRoute, ttsCacheState, bargeInType, ttfrMs, ttfaMs, localNluMs, cloudAsrMs,
                    llmTotalMs, llmTtftMs, arbiterWaitMs, ttsSynthMs, ttsStartupMs, latencyState,
                    hasLateEvent, hasBadPayload, hasConflict, clockSkewMs, asrCloud, asrLocal,
                    null, audioPath, revision, createdMs, updatedMs);
        }

        public TurnFact {
            sessionId = nullToEmpty(sessionId);
            deviceId = nullToEmpty(deviceId);
            deviceModel = nullToEmpty(deviceModel);
            appFlavor = normalizeFlavorForStorage(appFlavor);
            appVersion = nullToEmpty(appVersion);
            configVersion = nullToEmpty(configVersion);
            entryType = blankToDefault(entryType, "unknown");
            domain = blankToDefault(domain, "unknown");
            operationId = nullToEmpty(operationId);
            arbiterState = blankToDefault(arbiterState, "absent");
            executionState = blankToDefault(executionState, "absent");
            playbackState = blankToDefault(playbackState, "absent");
            primaryFailure = blankToDefault(primaryFailure, "none");
            finalRoute = blankToDefault(finalRoute, "absent");
            cloudRoute = blankToDefault(cloudRoute, "absent");
            ttsCacheState = blankToDefault(ttsCacheState, "absent");
            bargeInType = blankToDefault(bargeInType, "none");
            latencyState = blankToDefault(latencyState, "missing");
        }

        /** Copy with the persistence lifecycle fields assigned by the batch pipeline. */
        public TurnFact withLifecycle(long newRevision, long newCreatedMs, long newUpdatedMs,
                                      String newAudioPath) {
            return new TurnFact(turnId, sessionId, deviceId, deviceModel, appFlavor, appVersion,
                    configVersion, entryType, domain, operationId, startEpochMs, endEpochMs,
                    bucket5m, arbiterState, executionState, playbackState, primaryFailure,
                    finalRoute, cloudRoute, ttsCacheState, bargeInType, ttfrMs, ttfaMs,
                    localNluMs, cloudAsrMs, llmTotalMs, llmTtftMs, arbiterWaitMs, ttsSynthMs,
                    ttsStartupMs, latencyState, hasLateEvent, hasBadPayload, hasConflict,
                    clockSkewMs, asrCloud, asrLocal, replyText, newAudioPath, newRevision,
                    newCreatedMs, newUpdatedMs);
        }

        /** Copy with only the audio path, revision and updated timestamp replaced. */
        public TurnFact withAudioPath(String newAudioPath, long newRevision, long newUpdatedMs) {
            return withLifecycle(newRevision, createdMs, newUpdatedMs, newAudioPath);
        }

        public boolean abnormal() {
            return !"none".equals(primaryFailure);
        }
    }

    /** One row of {@code v2_domain_operations}. {@code turnId} is nullable by design. */
    public record DomainOperation(
            String operationUid,
            String turnId,
            String deviceId,
            String appFlavor,
            String appVersion,
            String domain,
            String operationName,
            String outcome,
            Long durationMs,
            long finishedEpochMs,
            long createdMs) {

        public DomainOperation {
            deviceId = nullToEmpty(deviceId);
            appFlavor = normalizeFlavorForStorage(appFlavor);
            appVersion = nullToEmpty(appVersion);
            domain = blankToDefault(domain, "unknown");
            operationName = blankToDefault(operationName, "unknown");
            outcome = blankToDefault(outcome, "unknown");
        }
    }

    /** One row of {@code v2_sessions}. */
    public record SessionRow(
            String sessionId,
            String deviceId,
            String deviceModel,
            String appFlavor,
            String appVersion,
            String configVersion,
            String networkType,
            Long connectedMs,
            long lastActiveMs,
            long reconnectCount,
            Long clockOffsetMs,
            Long rttMs) {

        public SessionRow {
            deviceId = nullToEmpty(deviceId);
            deviceModel = nullToEmpty(deviceModel);
            appFlavor = normalizeFlavorForStorage(appFlavor);
            appVersion = nullToEmpty(appVersion);
            configVersion = nullToEmpty(configVersion);
            networkType = blankToDefault(networkType, "unknown");
        }
    }

    /** One row of {@code v2_device_ingest_health} (the autoincrement id is assigned by SQLite). */
    public record IngestHealthRow(
            String deviceId,
            String appFlavor,
            long bucket5m,
            long seqDelta,
            long droppedJson,
            long droppedAudio,
            long receivedMs) {

        public IngestHealthRow {
            deviceId = nullToEmpty(deviceId);
            appFlavor = normalizeFlavorForStorage(appFlavor);
        }
    }

    static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static String normalizeFlavorForStorage(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }
}
