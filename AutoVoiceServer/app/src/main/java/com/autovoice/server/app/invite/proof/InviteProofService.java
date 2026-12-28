package com.autovoice.server.app.invite.proof;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.contracts.invite.*;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import java.util.function.Predicate;

public final class InviteProofService implements VoiceAccess, UploadAccess {
    static final String BASE = "/api/invite/v1/";
    private static final String VOICE = "voice:connect";
    private static final String UPLOAD = "telemetry:write";
    private static final Set<String> UPLOAD_PATHS = Set.of("/api/telemetry/round", "/api/telemetry/events",
            "/api/telemetry/audio", "/api/v2/telemetry/ingest");

    private final DeviceAccess devices;
    private final CostLedger costs;
    private final Clock clock;
    private final String origin;
    private final SecureRandom random = new SecureRandom();
    private final Window<Boolean> challenges = new Window<>(60);
    // A proof can first arrive 60 seconds early and remain valid through the entire last second.
    private final Window<Boolean> used = new Window<>(121);
    private final Window<Grant> tokens = new Window<>(600);
    private final Window<DeviceIdentity> tickets = new Window<>(30);
    private final Window<Counter> rates = new Window<>(60);

    private record Grant(DeviceIdentity id, String scope) {}
    private static final class Counter { int count; }

    public InviteProofService(DeviceAccess devices, CostLedger costs, Clock clock, String publicOrigin) {
        URI uri = URI.create(publicOrigin);
        if (uri.getHost() == null || uri.getPort() == 443 || uri.getPort() == 0 || uri.getPort() > 65535
                || !publicOrigin.equals("https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort()))) {
            throw new IllegalArgumentException("Invalid invite origin");
        }
        this.devices = Objects.requireNonNull(devices);
        this.costs = Objects.requireNonNull(costs);
        this.clock = Objects.requireNonNull(clock);
        this.origin = publicOrigin;
    }

    synchronized void limitRequest(String ip, boolean activation) {
        long now = clock.millis();
        limit("all", 6000, now);
        limit("ip:" + ip, 600, now);
        if (activation) {
            limit("activate", 300, now);
            limit("activate:" + ip, 30, now);
        }
    }

    private void limit(String key, int max, long now) {
        Counter counter = rates.get(key, now);
        if (counter == null) {
            counter = new Counter();
            rates.put(key, counter, now);
        }
        if (counter.count >= max) throw new InviteDenied("rate_limited");
        counter.count++;
    }

    synchronized Map<String, Object> challenge() {
        long now = clock.millis();
        String nonce = secret();
        challenges.put(nonce, true, now);
        return Map.of("nonce", nonce, "serverTimeMs", now, "expiresIn", challenges.seconds);
    }

    Map<String, Object> activate(String code, String installationId, String alias, String dpop) {
        String jkt = verify(BASE + "activate", dpop, null);
        synchronized (this) {
            long now = clock.millis();
            limit("key:" + jkt, 10, now);
            limit("installation:" + installationId.toLowerCase(Locale.ROOT), 10, now);
        }
        DeviceIdentity id = devices.activate(code, installationId, jkt, alias);
        return Map.of("deviceId", id.deviceId());
    }

    Map<String, Object> token(String deviceId, String scope, String dpop) {
        if (!VOICE.equals(scope) && !UPLOAD.equals(scope)) throw new InviteDenied("invalid_token");
        String jkt = verify(BASE + "token", dpop, null);
        DeviceIdentity id = devices.renew(deviceId, jkt);
        if (!id.deviceId().equals(deviceId) || !id.jkt().equals(jkt)) throw new InviteDenied("invalid_token");
        checkActive(id, devices::active);
        String token = secret();
        synchronized (this) {
            tokens.put(token, new Grant(id, scope), clock.millis());
        }
        return Map.of("accessToken", token, "tokenType", "DPoP", "scope", scope, "expiresIn", tokens.seconds);
    }

    Map<String, Object> ticket(String authorization, String dpop) {
        DeviceIdentity id = validate(BASE + "ticket", VOICE, authorization, dpop);
        String ticket = secret();
        synchronized (this) {
            tickets.put(ticket, id, clock.millis());
        }
        return Map.of("ticket", ticket, "deviceId", id.deviceId(), "expiresIn", tickets.seconds);
    }

    @Override
    public DeviceIdentity authorize(String method, String path, String authorization, String dpop) {
        if (!"POST".equals(method) || path == null || !UPLOAD_PATHS.contains(path)) {
            throw new InviteDenied("invalid_proof");
        }
        return validate(path, UPLOAD, authorization, dpop);
    }

    private DeviceIdentity validate(String path, String scope, String authorization, String dpop) {
        if (authorization == null || authorization.length() != 48 || !authorization.startsWith("DPoP ")) {
            throw new InviteDenied("invalid_token");
        }
        String token = authorization.substring(5);
        String jkt = verify(path, dpop, token);
        Grant grant;
        synchronized (this) {
            grant = tokens.get(token, clock.millis());
        }
        if (grant == null || !grant.scope.equals(scope) || !grant.id.jkt().equals(jkt)) {
            throw new InviteDenied("invalid_token");
        }
        return checkActive(grant.id, devices::active);
    }

    private String verify(String path, String compact, String token) {
        Dpop.Proof proof = Dpop.verify(compact, origin + path, token);
        synchronized (this) {
            long now = clock.millis();
            long seconds = Math.floorDiv(now, 1000);
            String key = proof.jkt() + ":" + proof.jti();
            if (proof.iat() < seconds - 60 || proof.iat() > seconds + 60
                    || used.get(key, now) != null || challenges.get(proof.nonce(), now) == null) {
                throw new InviteDenied("invalid_proof");
            }
            limit("proof:" + proof.jkt(), 300, now);
            used.put(key, true, now);
            challenges.entries.remove(proof.nonce());
        }
        return proof.jkt();
    }

    @Override
    public DeviceIdentity consume(String ticket, String deviceId) {
        DeviceIdentity id;
        synchronized (this) {
            id = tickets.get(ticket, clock.millis());
            tickets.entries.remove(ticket);
        }
        if (id == null || !id.deviceId().equals(deviceId)) throw new InviteDenied("invalid_ticket");
        return checkActive(id, devices::active);
    }

    private static DeviceIdentity checkActive(DeviceIdentity id, Predicate<DeviceIdentity> active) {
        boolean valid;
        try {
            valid = active.test(id);
        } catch (RuntimeException unavailable) {
            throw new InviteDenied("service_unavailable");
        }
        if (!valid) throw new InviteDenied("device_revoked");
        return id;
    }

    @Override public boolean active(DeviceIdentity id) { return devices.active(id); }
    @Override public boolean reserve(DeviceIdentity id, String attemptId, CostLedger.Quote quote) {
        return costs.reserve(id, attemptId, quote);
    }
    @Override public void settle(String attemptId, CostLedger.Amount amount) {
        costs.settle(attemptId, amount);
    }
    @Override public boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits) {
        return costs.charge(id, voiceMillis, modelUnits);
    }

    private String secret() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    // Fixed lifetimes keep insertion order aligned with expiry. Guarded by the service monitor.
    private static final class Window<T> {
        private record Entry<T>(T value, long expiry) {}
        final int seconds;
        final LinkedHashMap<String, Entry<T>> entries = new LinkedHashMap<>();

        Window(int seconds) { this.seconds = seconds; }

        T get(String key, long now) {
            Entry<T> item = entries.get(key);
            return item == null || now >= item.expiry ? null : item.value;
        }

        void put(String key, T value, long now) {
            while (!entries.isEmpty() && now >= entries.firstEntry().getValue().expiry) {
                entries.pollFirstEntry();
            }
            if (entries.size() >= 16384) throw new InviteDenied("rate_limited");
            entries.putLast(key, new Entry<>(value, now + seconds * 1000L));
        }
    }
}
