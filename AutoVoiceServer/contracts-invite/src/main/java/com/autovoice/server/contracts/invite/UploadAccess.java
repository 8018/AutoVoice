package com.autovoice.server.contracts.invite;

import com.autovoice.server.contracts.cost.DeviceIdentity;

public interface UploadAccess {
    DeviceIdentity authorize(String method, String path, String authorization, String dpop);
}
