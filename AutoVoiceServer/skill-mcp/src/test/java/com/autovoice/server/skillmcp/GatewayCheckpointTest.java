package com.autovoice.server.skillmcp;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GatewayCheckpointTest {
    @TempDir Path dir;
    private final AtomicLong nanos = new AtomicLong();

    private static SkillConfig row(long revision, String auth) {
        return new SkillConfig("alpha", "alpha", "", "llm", "https://example.invalid",
                "Authorization", auth, "[]", true, revision, List.of());
    }

    private static PlatformConfig release(long seq, String hash) {
        return new PlatformConfig("release" + seq, seq, hash.repeat(64), seq > 1 ? "release" + (seq - 1) : "",
                List.of(hash.repeat(64)), "", "", List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), Map.of(), Map.of());
    }

    @Test void staleAuthorityCannotRenewButAnonymousConnectionsContinue() {
        var policy = new CredentialRevocations(dir.resolve("gateway.json"), nanos::get);
        var credential = row(3, "env:secret");
        assertThrows(McpToolException.class, () -> policy.check(credential));
        policy.confirm(Map.of("alpha", 2L), 0);
        nanos.set(TimeUnit.SECONDS.toNanos(60) - 1);
        policy.check(credential);
        assertThrows(IllegalArgumentException.class, () -> policy.confirm(Map.of(), nanos.get()));
        nanos.incrementAndGet();
        assertThrows(McpToolException.class, () -> policy.check(credential));
        policy.check(row(3, ""));
        policy.confirm(Map.of("alpha", 2L), nanos.get());
        policy.check(credential);
        assertThrows(McpToolException.class, () -> policy.check(row(1, "env:old")));
    }

    @Test void durableGenerationRejectsRollbackAndConflictsButAllowsNewReleases() {
        var path = dir.resolve("gateway.json");
        var policy = new CredentialRevocations(path, nanos::get);
        policy.installed(release(2, "b"));
        policy.confirm(Map.of("alpha", 2L), 0);
        var cold = new CredentialRevocations(path, nanos::get);
        assertEquals(Map.of("alpha", 2L), cold.acknowledged());
        assertThrows(IllegalArgumentException.class, () -> cold.observe(release(1, "a")));
        assertThrows(IllegalArgumentException.class, () -> cold.observe(release(2, "c")));
        cold.observe(release(2, "b"));
        cold.observe(release(3, "c"));
        cold.installed(release(3, "c"));
        assertEquals(3, GatewayCheckpoint.load(path).sequence());
        assertEquals(Map.of("alpha", 2L), GatewayCheckpoint.load(path).revokedThrough());
    }

    @Test void ioFailureBlocksImmediatelyButCannotBeAcknowledgedUntilDurable() throws Exception {
        var path = dir.resolve("gateway.json");
        var policy = new CredentialRevocations(path, nanos::get);
        policy.confirm(Map.of(), 0);
        Files.createDirectory(path);
        assertThrows(IllegalStateException.class, () -> policy.confirm(Map.of("alpha", 2L), 0));
        assertTrue(policy.blocks(row(1, "")));
        assertTrue(policy.acknowledged().isEmpty());
        Files.delete(path);
        policy.confirm(Map.of("alpha", 2L), 0);
        assertEquals(Map.of("alpha", 2L), GatewayCheckpoint.load(path).revokedThrough());
        Files.writeString(path, "{}");
        assertThrows(IllegalStateException.class, () -> new CredentialRevocations(path, nanos::get));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":2,\"a\":1}", "{\"a\":1.1}", "{\"a\":\"1\"}", "{\"a\":0}"})
    void malformedLocalHistoryCannotDowngradeARevocation(String entries) throws Exception {
        var path = dir.resolve("gateway.json");
        Files.writeString(path, "{\"sequence\":0,\"releaseId\":\"\",\"hash\":\"\",\"revokedThrough\":" + entries + "}");
        assertThrows(IllegalStateException.class, () -> GatewayCheckpoint.load(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{\"a\":1.5}", "{\"a\":2,\"a\":1}", "{} {}", "{\"a\":\"2\"}"})
    void malformedRevocationResponsesAreNotAccepted(String body) {
        assertThrows(java.io.IOException.class, () -> GatewayCheckpoint.watermarks(body.getBytes()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.invalid/mcp?key=test", "https://example.invalid/?custom=x",
            "https://user:password@example.invalid/mcp", "https://example.invalid/#opaque", "malformed"})
    void opaqueEndpointRequiresFreshAuthorityEvenWithoutHeader(String url) {
        var policy = new CredentialRevocations(dir.resolve("gateway.json"), nanos::get);
        var config = new SkillConfig("alpha", "alpha", "", "llm", url, "", "", "[]", true, 1, List.of());
        assertTrue(policy.blocks(config));
        policy.confirm(Map.of(), 0);
        assertFalse(policy.blocks(config));
        nanos.set(TimeUnit.SECONDS.toNanos(60));
        assertTrue(policy.blocks(config));
        policy.confirm(Map.of(), nanos.get());
        assertFalse(policy.blocks(config));
        policy.confirm(Map.of("alpha", 1L), nanos.get());
        assertTrue(policy.blocks(config));
    }

    @Test void diskRegressionIsNotAcknowledgedUntilRepaired() throws Exception {
        var file = dir.resolve("gateway.json");
        var hot = new CredentialRevocations(file, nanos::get);
        hot.installed(release(1, "a"));
        byte[] backup = Files.readAllBytes(file);
        hot.confirm(Map.of("alpha", 2L), 0);
        hot.installed(release(2, "b"));
        Files.write(file, backup);
        assertTrue(hot.acknowledged().isEmpty());
        hot.confirm(Map.of("alpha", 2L), 1);
        assertEquals(2, GatewayCheckpoint.load(file).sequence());
        var cold = new CredentialRevocations(file, nanos::get);
        assertThrows(IllegalArgumentException.class, () -> cold.confirm(Map.of(), 2));
        assertEquals(hot.acknowledged(), cold.acknowledged());
        Files.delete(file);
        assertTrue(hot.acknowledged().isEmpty());
        hot.installed(release(2, "b"));
        assertEquals(Map.of("alpha", 2L), GatewayCheckpoint.load(file).revokedThrough());
        Files.writeString(file, "{}");
        assertTrue(hot.acknowledged().isEmpty());
        assertThrows(IllegalStateException.class, () -> hot.confirm(Map.of("alpha", 2L), 3));
        assertEquals("{}", Files.readString(file));
    }

    private PlatformConfig pinned(String hash, boolean trusted) {
        var revoked = hash.isEmpty();
        return new PlatformConfig("release1", 1, "a".repeat(64), "", List.of(), "", "",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of("alpha", 1L),
                revoked ? Map.of("alpha", 2L) : Map.of(),
                revoked ? Map.of() : Map.of("alpha", hash.repeat(64)), trusted);
    }

    @Test void v1RequiresTrustedUpgradeAndSameGenerationCannotDrift() throws Exception {
        var file = dir.resolve("gateway.json");
        Files.writeString(file, "{\"sequence\":1,\"releaseId\":\"release1\",\"hash\":\"" + "a".repeat(64)
                + "\",\"revokedThrough\":{\"other\":3}}");
        var hot = new CredentialRevocations(file, nanos::get);
        hot.confirm(Map.of("other", 3L), 0);
        assertThrows(IllegalArgumentException.class, () -> hot.observe(pinned("a", false)));
        hot.observe(pinned("a", true));
        nanos.set(TimeUnit.SECONDS.toNanos(60));
        assertThrows(IllegalStateException.class, () -> hot.installed(pinned("a", true)));
        assertTrue(GatewayCheckpoint.load(file).legacy());
        hot.confirm(Map.of("other", 3L), nanos.get());
        hot.installed(pinned("a", true));
        var cold = new CredentialRevocations(file, nanos::get);
        assertFalse(GatewayCheckpoint.load(file).legacy());
        assertEquals(Map.of("other", 3L), cold.acknowledged());
        cold.observe(pinned("a", true));
        assertThrows(IllegalArgumentException.class, () -> cold.observe(pinned("b", true)));
        assertThrows(IllegalArgumentException.class, () -> cold.observe(release(1, "a")));
        cold.observe(pinned("", true));
        cold.installed(pinned("", true));
        assertTrue(GatewayCheckpoint.load(file).bindings().isEmpty());
    }
}
