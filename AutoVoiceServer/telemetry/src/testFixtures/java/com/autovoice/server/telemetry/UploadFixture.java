package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.cost.DeviceIdentity;

public final class UploadFixture {
    private UploadFixture() {}

    public static TelemetryService.DeviceRoundPayload bind(DeviceIdentity id, TelemetryService.DeviceRoundPayload round) {
        return new UploadOwner(id).round(round);
    }
}
