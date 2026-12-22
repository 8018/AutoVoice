package com.autovoice.server.contracts.invite;

public record DeviceIdentity(String memberId, String deviceId, long version, String jkt) {}
