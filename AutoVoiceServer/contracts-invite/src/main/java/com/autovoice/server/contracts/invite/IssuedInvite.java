package com.autovoice.server.contracts.invite;

public record IssuedInvite(String memberId, String inviteId, String code, long expiresAtMs) {
    @Override
    public String toString() {
        return "IssuedInvite[memberId=" + memberId + ", inviteId=" + inviteId + ", expiresAtMs=" + expiresAtMs + "]";
    }
}
