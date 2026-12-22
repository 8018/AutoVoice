package com.autovoice.server.contracts.invite;

public interface VoiceAccess {
    DeviceIdentity consume(String ticket, String deviceId);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
}
