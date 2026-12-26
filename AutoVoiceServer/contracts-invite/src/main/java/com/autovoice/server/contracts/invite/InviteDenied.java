package com.autovoice.server.contracts.invite;

public final class InviteDenied extends RuntimeException {
    public InviteDenied(String code) {
        super(code);
    }

    public String code() {
        return getMessage();
    }
}
