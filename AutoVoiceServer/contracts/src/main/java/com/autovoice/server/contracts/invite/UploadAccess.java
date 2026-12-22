package com.autovoice.server.contracts.invite;

public interface UploadAccess {
    DeviceIdentity authorize(String method, String path, String authorization, String dpop);
}
