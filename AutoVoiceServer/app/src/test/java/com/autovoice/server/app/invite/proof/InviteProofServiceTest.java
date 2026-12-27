package com.autovoice.server.app.invite.proof;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.contracts.invite.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigInteger;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static com.autovoice.server.app.invite.proof.InviteProofService.BASE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InviteProofServiceTest {
    private static final String ORIGIN = "https://example.org";
    private static final String UPLOAD = "/api/telemetry/events";
    private static final String TOKEN = BASE + "token";
    private static final String TICKET = BASE + "ticket";
    private final AtomicLong now = new AtomicLong(1700000000000L);
    private final DeviceAccess store = mock(DeviceAccess.class);
    private final InviteProofService service;
    private final DeviceIdentity id;
    private final KeyPair keys;
    private final String header;

    InviteProofServiceTest() throws Exception {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        service = new InviteProofService(store, mock(CostLedger.class), clock, ORIGIN);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        keys = generator.generateKeyPair();
        var point = ((ECPublicKey) keys.getPublic()).getW();
        String jwk = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + coord(point.getAffineX())
                + "\",\"y\":\"" + coord(point.getAffineY()) + "\"}";
        header = "{\"typ\":\"dpop+jwt\",\"alg\":\"ES256\",\"jwk\":" + jwk + "}";
        id = new DeviceIdentity("member", "device", 1, hash(jwk));
        when(store.renew("device", id.jkt())).thenReturn(id);
        when(store.active(id)).thenReturn(true);
    }

    @Test void concurrentNonceAndTicketConsumption() throws Exception {
        String proof = proof(TOKEN, null);
        once(() -> service.token("device", "voice:connect", proof));
        String ticket = ticket(token("voice:connect"));
        once(() -> service.consume(ticket, "device"));
    }

    private void once(Callable<Object> task) throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            int count = 0;
            Callable<Boolean> attempt = () -> {
                try { task.call(); return true; }
                catch (InviteDenied denied) { return false; }
            };
            for (var result : pool.invokeAll(Collections.nCopies(16, attempt))) {
                if (result.get()) count++;
            }
            assertEquals(1, count);
        }
    }

    @Test void expiryAndRevocation() throws Exception {
        String token = token("voice:connect");
        String first = ticket(token);
        String second = ticket(token);
        assertThrows(InviteDenied.class, () -> service.consume(first, "other"));
        assertThrows(InviteDenied.class, () -> service.consume(first, "device"));
        now.addAndGet(30000);
        assertThrows(InviteDenied.class, () -> service.consume(second, "device"));
        String pending = ticket(token);
        when(store.active(id)).thenReturn(false);
        assertThrows(InviteDenied.class, () -> service.consume(pending, "device"));
        assertThrows(InviteDenied.class, () -> ticket(token));
        when(store.active(id)).thenReturn(true);
        now.addAndGet(570000);
        assertThrows(InviteDenied.class, () -> ticket(token));
    }

    @Test void scopesAudienceKeyAndTokenBinding() throws Exception {
        String token = token("telemetry:write");
        String auth = "DPoP " + token;
        assertEquals(id, service.authorize("POST", UPLOAD, auth, proof(UPLOAD, token)));
        assertThrows(InviteDenied.class, () -> ticket(token));
        String voice = token("voice:connect");
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, "DPoP " + voice, proof(UPLOAD, voice)));
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, auth, proof(UPLOAD, voice)));
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, auth, proof(TICKET, token)));
        assertThrows(InviteDenied.class, () -> service.authorize("POST", "/admin", auth, proof("/admin", token)));
        String foreign = claims(UPLOAD, token).replace("example.org", "elsewhere.org");
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, auth, sign(header, foreign)));
        var other = new InviteProofServiceTest();
        String wrongKey = other.sign(other.header, claims(UPLOAD, token));
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, auth, wrongKey));
        when(store.active(id)).thenReturn(false);
        assertThrows(InviteDenied.class, () -> service.authorize("POST", UPLOAD, auth, proof(UPLOAD, token)));
    }

    @Test void rejectMalformedHeadersStaleTimeAndReusedJti() throws Exception {
        String claims = claims(TOKEN, null);
        for (String invalid : List.of(header.replace("ES256", "none"),
                header.replace("EC\"", "EC\",\"d\":\"secret\""),
                header.replace("\"alg\"", "\"alg\":\"ES256\",\"alg\""),
                header.replace("\"typ\"", "\"jku\":\"https://example.org\",\"typ\""))) {
            assertThrows(InviteDenied.class, () -> issue(sign(invalid, claims)));
        }
        assertThrows(InviteDenied.class, () -> issue(sign(header, claims.replace("POST", "GET"))));
        assertThrows(InviteDenied.class, () -> issue(sign(header, claims.replace("1700000000", "1700000061"))));
        assertThrows(InviteDenied.class, () -> issue(sign(header, claims.replace("1700000000", "1699999939"))));
        var other = new InviteProofServiceTest();
        assertThrows(InviteDenied.class, () -> issue(other.sign(header, claims)));
        issue(sign(header, claims));
        String reused = claims.replaceAll("\"nonce\":\"[^\"]+\"", "\"nonce\":\"" + service.challenge().get("nonce") + "\"");
        assertThrows(InviteDenied.class, () -> issue(sign(header, reused)));
        String old = proof(TOKEN, null);
        now.addAndGet(60000);
        assertThrows(InviteDenied.class, () -> issue(old));
    }

    @Test void httpNoStoreUniformErrorsBoundedBodyAndRate() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new InviteController(service)).build();
        String path = BASE + "activate";
        String json = "{\"code\":\"demo\",\"installationId\":\"abc\"}";
        when(store.activate("demo", "abc", id.jkt(), "")).thenReturn(id)
                .thenThrow(new IllegalStateException("sensitive"));
        mvc.perform(post(path).contentType("application/json").content(json).header("DPoP", proof(path, null)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.deviceId").value("device"));
        mvc.perform(post(path).contentType("application/json").content(json).header("DPoP", proof(path, null)))
                .andExpect(status().isServiceUnavailable()).andExpect(content().string("{\"error\":\"service_unavailable\"}"));
        mvc.perform(post(path).contentType("application/json").content(json).header("DPoP", "x", "y"))
                .andExpect(status().isBadRequest()).andExpect(content().string("{\"error\":\"invite_invalid\"}"));
        mvc.perform(post(BASE + "challenge").contentType("application/json").content(" ".repeat(4096) + "{}"))
                .andExpect(status().isUnauthorized());
        for (int i = 0; i < 27; i++) service.limitRequest("127.0.0.1", true);
        mvc.perform(post(path).contentType("application/json").content(json)).andExpect(status().isTooManyRequests());
    }

    @Test void capacityDoesNotEvictLiveChallenges() throws Exception {
        String first = proof(TOKEN, null);
        for (int i = 1; i < 16384; i++) service.challenge();
        assertEquals("rate_limited", assertThrows(InviteDenied.class, service::challenge).code());
        issue(first);
        now.addAndGet(60000);
        issue(proof(TOKEN, null));
    }

    @Test void failedStoreCheckNeverLeaksDetails() throws Exception {
        String pending = ticket(token("voice:connect"));
        when(store.active(id)).thenThrow(new IllegalStateException("sensitive"));
        InviteDenied denied = assertThrows(InviteDenied.class, () -> service.consume(pending, "device"));
        assertEquals("service_unavailable", denied.code());
        assertNull(denied.getCause());
    }

    private void issue(String proof) { service.token("device", "voice:connect", proof); }

    private String token(String scope) throws Exception {
        return (String) service.token("device", scope, proof(TOKEN, null)).get("accessToken");
    }

    private String ticket(String token) throws Exception {
        return (String) service.ticket("DPoP " + token, proof(TICKET, token)).get("ticket");
    }

    private String proof(String path, String token) throws Exception {
        return sign(header, claims(path, token));
    }

    private String claims(String path, String token) throws Exception {
        return "{\"htu\":\"" + ORIGIN + path + "\",\"htm\":\"POST\",\"iat\":" + now.get() / 1000
                + ",\"jti\":\"" + UUID.randomUUID() + "\",\"nonce\":\"" + service.challenge().get("nonce")
                + "\"" + (token == null ? "" : ",\"ath\":\"" + hash(token) + "\"") + "}";
    }

    private String sign(String header, String claims) throws Exception {
        String unsigned = encode(header.getBytes(UTF_8)) + "." + encode(claims.getBytes(UTF_8));
        Signature signer = Signature.getInstance("SHA256withECDSAinP1363Format");
        signer.initSign(keys.getPrivate());
        signer.update(unsigned.getBytes(UTF_8));
        return unsigned + "." + encode(signer.sign());
    }

    private static String coord(BigInteger value) {
        return encode(HexFormat.of().parseHex("%064x".formatted(value)));
    }

    private static String hash(String value) throws Exception {
        return encode(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
