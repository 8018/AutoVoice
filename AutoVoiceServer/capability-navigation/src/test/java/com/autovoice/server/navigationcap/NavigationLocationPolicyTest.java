package com.autovoice.server.navigationcap;

import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NavigationLocationPolicyTest {
    @Test void nearbySearchDoesNotRequireReverseGeocoding() {
        var fresh = RequestLocation.replace(new SessionContext("public", "zh", Map.of()),
                Map.of("latitude", 39.9, "longitude", 116.4), System.currentTimeMillis());
        String policy = NavigationLocationPolicy.planningPolicy(fresh);
        assertTrue(policy.contains("直接调用resolve_navigation"), policy);
        assertFalse(policy.contains("城市未知时询问用户"), policy);
    }

    // UTF-8 baselines from ff737c69 before moving the prompt out of contracts.
    @Test void promptBytesRemainStableAcrossLocationExpiry() throws Exception {
        check(null, "4e57555f1bfdc83f380cb31556e5002ad75637f76b2885c1979f2d32d8ad3c3a");
        check(atAge(40), "4cfeefb4187f3a11fa8c34281be7207aa3f4f6ed4afd218e5a7e936dbcc0571f");
        check(atAge(120_001), "8aa2674d6abefab06542fc7ecf513bbc4115389a4d5045981444d3b797231223");
        check(atAge(86_400_001), "87a85946816051f3eba7c7978ca0802d4097adbce12bea48cddb2be7202cdcce");
    }

    private static SessionContext atAge(long age) {
        long now = 1_800_000_000_000L;
        var fix = new RequestLocation(31, 121, "GCJ02", now - age, age, 25.0, "gps", now, 31.0, 121.0, "上海");
        return new SessionContext("public", "zh", Map.of(RequestLocation.ATTR, fix,
                "requestClock", Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)));
    }

    private static void check(SessionContext context, String expected) throws Exception {
        byte[] prompt = NavigationLocationPolicy.planningPolicy(context).getBytes(StandardCharsets.UTF_8);
        assertEquals(expected, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(prompt)));
    }
}
