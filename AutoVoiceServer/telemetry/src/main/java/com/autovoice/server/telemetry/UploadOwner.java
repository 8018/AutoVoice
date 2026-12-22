package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.invite.DeviceIdentity;
import com.autovoice.server.contracts.telemetry.TelemetryEnvelopeV2;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryEventV2;
import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Bind before asynchronous persistence. Raw IDs are client-local, even across v1/v2 dual posts. */
record UploadOwner(DeviceIdentity id) {
    static UploadOwner from(HttpServletRequest request) {
        return (UploadOwner) request.getAttribute(UploadOwner.class.getName());
    }

    String device(String claimed) {
        check(claimed, id.deviceId());
        return id.deviceId();
    }

    private static void check(Object claimed, String expected) {
        if (claimed != null && !claimed.toString().isBlank() && !claimed.equals(expected)) {
            throw new IllegalArgumentException("identity mismatch");
        }
    }

    String turn(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing id");
        String key = id.memberId() + "\0" + id.deviceId() + "\0" + id.version() + "\0" + raw;
        try {
            return "inv-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Map<String, Object> payload(Map<String, Object> raw, String record) {
        check(raw.get("deviceId"), id.deviceId());
        check(raw.get("device_id"), id.deviceId());
        check(raw.get("memberId"), id.memberId());
        check(raw.get("member_id"), id.memberId());
        check(raw.get("subject"), id.memberId());
        check(raw.get("recordId"), record);
        Map<String, Object> bound = new HashMap<>(raw);
        bound.put("memberId", id.memberId());
        bound.put("deviceId", id.deviceId());
        if (record != null) bound.put("recordId", turn(record));
        bound.remove("eventUid");
        bound.remove("event_uid");
        return bound;
    }

    TelemetryService.DeviceRoundPayload round(TelemetryService.DeviceRoundPayload round) {
        if (round == null) throw new IllegalArgumentException("missing round");
        String raw = round.utteranceId();
        if (raw == null || raw.isBlank()) raw = round.recordId();
        check(round.recordId(), raw);
        String key = turn(raw);
        String record = raw;
        List<TelemetryEvent> events = round.events() == null ? List.of() : round.events().stream().map(event -> {
            if (event == null) throw new IllegalArgumentException("missing event");
            check(event.subject(), id.memberId());
            check(event.recordId(), record);
            var data = payload(event.payload(), record);
            if (event.seq() != null) data.put("eventUid", turn(record + ":client:" + event.seq()));
            return new TelemetryEvent(event.stage(), event.tsMs(), event.level(), data, id.memberId(),
                    round.sessionId(), key, event.request(), event.configVersion(), event.result(), event.reason(),
                    event.sessionId(), key, event.seq());
        }).toList();
        return new TelemetryService.DeviceRoundPayload(key, round.sessionId(), device(round.deviceId()),
                round.source(), round.startMs(), round.endMs(), events, key);
    }

    TelemetryEnvelopeV2 envelope(TelemetryEnvelopeV2 envelope) {
        return new TelemetryEnvelopeV2(2, device(envelope.deviceId()), envelope.deviceModel(), envelope.appFlavor(),
                envelope.appVersion(), envelope.configVersion(), envelope.networkType(), envelope.clientHealth(),
                envelope.events().stream().map(this::event).toList());
    }

    private TelemetryEventV2 event(TelemetryEventV2 e) {
        if (e == null || !"client".equals(e.emitter())) throw new IllegalArgumentException("invalid emitter");
        return new TelemetryEventV2(turn(e.eventUid()), e.turnId() == null ? null : turn(e.turnId()),
                e.sessionId(), e.spanId(), e.parentSpanId(), "client", e.stage(), e.phase(), e.eventEpochMs(),
                e.deviceMonoMs(), e.durationMs(), e.level(), e.result(), e.reason(), e.domain(), e.operationId(),
                payload(e.payload(), e.turnId()));
    }
}
