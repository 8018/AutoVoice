package com.autovoice.server.contracts.invite;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public record DeviceIdentity(String memberId, String deviceId, long version, String jkt) {
    /** Same opaque key for gateway observations and device uploads within one enrollment. */
    public String telemetryId(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing id");
        String key = memberId + "\0" + deviceId + "\0" + version + "\0" + raw;
        try {
            return "inv-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
