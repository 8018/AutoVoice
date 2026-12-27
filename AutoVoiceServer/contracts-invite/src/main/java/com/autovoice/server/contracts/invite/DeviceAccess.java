package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.cost.DeviceIdentity;

public interface DeviceAccess {
    DeviceIdentity activate(String code, String installationId, String jkt, String alias);
    DeviceIdentity renew(String deviceId, String jkt);
    boolean active(DeviceIdentity id);
}
