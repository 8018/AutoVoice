package com.autovoice.server.contracts.invite;

import java.util.List;

public interface InviteStore {
    DeviceIdentity activate(String code, String installationId, String jkt, String alias);
    DeviceIdentity renew(String deviceId, String jkt);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
    IssuedInvite create(String note);
    IssuedInvite replace(String memberId);
    boolean cancel(String inviteId);
    boolean revoke(String deviceId);
    List<MemberView> members();
}
