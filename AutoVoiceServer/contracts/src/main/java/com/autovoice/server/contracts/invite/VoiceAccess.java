package com.autovoice.server.contracts.invite;

public interface VoiceAccess {
    DeviceIdentity consume(String ticket, String deviceId);
    boolean reserve(DeviceIdentity id, String attemptId, CostLedger.Quote quote);
    void settle(String attemptId, CostLedger.Amount amount);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
}
