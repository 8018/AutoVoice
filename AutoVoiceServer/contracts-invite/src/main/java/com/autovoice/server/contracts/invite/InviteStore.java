package com.autovoice.server.contracts.invite;

import java.util.List;

public interface InviteStore {
    IssuedInvite create(String note);
    IssuedInvite replace(String memberId);
    boolean cancel(String inviteId);
    boolean revoke(String deviceId);
    List<MemberView> members();
}
