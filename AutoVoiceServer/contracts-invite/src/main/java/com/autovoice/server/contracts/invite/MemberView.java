package com.autovoice.server.contracts.invite;

public record MemberView(
        String memberId, String note, String deviceId, String alias, long activatedAtMs,
        String status, String inviteId, long expiresAtMs, long voiceMillis, long modelUnits) {}
