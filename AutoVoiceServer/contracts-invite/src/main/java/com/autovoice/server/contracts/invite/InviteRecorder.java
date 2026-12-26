package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryEvent;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;

import java.util.HashMap;
import java.util.List;

/** Unbound model calls in invite mode must never create a raw-ID round. */
public final class InviteRecorder implements TelemetryRecorder {
    private final TelemetryRecorder store;
    private final DeviceIdentity owner;

    private InviteRecorder(TelemetryRecorder store, DeviceIdentity owner) {
        this.store = store;
        this.owner = owner;
    }

    public static TelemetryRecorder requireIdentity(TelemetryRecorder store) {
        return new InviteRecorder(store, null);
    }

    public static TelemetryRecorder bind(TelemetryRecorder downstream, DeviceIdentity owner) {
        if (owner == null || owner.memberId() == null || owner.memberId().isBlank()
                || owner.deviceId() == null || owner.deviceId().isBlank() || owner.version() <= 0)
            return NoopTelemetryRecorder.INSTANCE;
        if (downstream instanceof InviteRecorder existing) {
            if (existing.owner != null)
                return owner.equals(existing.owner) ? existing : NoopTelemetryRecorder.INSTANCE;
            downstream = existing.store;
        }
        return new InviteRecorder(downstream, owner);
    }

    @Override public boolean capturesTranscripts() {
        return store != null && store.capturesTranscripts();
    }

    @Override public void record(String raw, TelemetryEvent event) {
        if (owner == null || raw == null || raw.isBlank() || event == null) return;
        String key = owner.telemetryId(raw);
        store.record(key, bindEvent(key, event));
    }

    @Override public void recordRecognition(String raw, TelemetryEvent event, String transcript) {
        if (owner == null || raw == null || raw.isBlank() || event == null) return;
        String key = owner.telemetryId(raw);
        TelemetryEvent bound = bindEvent(key, event);
        if (capturesTranscripts()) {
            store.recordRecognition(key, bound, transcript);
        } else {
            store.record(key, bound);
        }
    }

    private TelemetryEvent bindEvent(String key, TelemetryEvent event) {
        var payload = new HashMap<>(event.payload());
        payload.keySet().removeAll(List.of("error", "eventUid", "event_uid",
                "member_id", "device_id", "subject"));
        if (!capturesTranscripts()) {
            payload.keySet().removeAll(List.of("text", "reply", "asrText", "llmText", "speakText", "ttsText"));
        }
        payload.put("recordId", key);
        payload.put("deviceId", owner.deviceId());
        payload.put("memberId", owner.memberId());
        return new TelemetryEvent(event.stage(), event.tsMs(), event.level(), payload,
                owner.memberId(), event.session(), key, event.request(), event.configVersion(),
                event.result(), event.reason(), event.sessionId(), key, event.seq());
    }
}
