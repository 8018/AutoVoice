package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.contracts.cost.CostLedger;

public interface VoiceAccess {
    DeviceIdentity consume(String ticket, String deviceId);
    boolean reserve(DeviceIdentity id, String attemptId, CostLedger.Quote quote);
    void settle(String attemptId, CostLedger.Amount amount);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
}
