package com.autovoice.server.app.invite.core;

import com.autovoice.server.contracts.invite.DeviceIdentity;
import com.autovoice.server.contracts.invite.InviteDenied;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class SqliteInviteStoreTest {
    @TempDir Path dir;
    private final Clock start = Clock.fixed(Instant.parse("2026-01-01T15:59:59Z"), ZoneId.of("Asia/Shanghai"));

    private SqliteInviteStore open(long seconds) {
        return new SqliteInviteStore(dir.resolve("db"), Clock.offset(start, java.time.Duration.ofSeconds(seconds)),
                100, 10, 150, 15);
    }

    @Test
    void onlyOneDeviceWinsAndRetriesDoNotChangeTheBinding() throws Exception {
        var db = open(0);
        var invite = db.create("member");
        String code = invite.code();
        assertTrue(code.matches("[0-9A-HJKMNP-TV-Z]{16}"));
        assertFalse(invite.toString().contains(code));
        assertEquals("pending", db.members().getFirst().status());
        var results = race(i -> {
            try {
                return open(0).activate(code, "install" + i, "key" + i, "phone").jkt();
            } catch (InviteDenied denied) {
                assertEquals("invite_invalid", denied.code());
                return "";
            }
        });
        assertEquals(1, results.stream().filter(String::isEmpty).count());
        int winner = 1 - results.indexOf("");
        String installation = "install" + winner;
        String key = "key" + winner;
        String formatted = " " + code.substring(0, 4) + "-" + code.substring(4).toLowerCase(Locale.ROOT);
        var id = open(0).activate(formatted, installation, key, "renamed");
        assertEquals(id, db.renew(db.members().getFirst().deviceId(), key));
        assertEquals("phone", db.members().getFirst().alias());
        assertThrows(InviteDenied.class, () -> db.activate(code, "other", key, ""));
        assertThrows(InviteDenied.class, () -> db.activate(code, installation, "other", ""));
        assertThrows(InviteDenied.class, () -> db.renew(id.deviceId(), "other"));
        assertFalse(db.cancel(invite.inviteId()));
        assertFalse(new String(Files.readAllBytes(dir.resolve("db")), StandardCharsets.ISO_8859_1).contains(code));
    }

    @Test
    void failedAuditRollsBackDeviceAndInviteTogether() throws Exception {
        var db = open(0);
        var old = db.activate(db.create("").code(), "A", "a", "");
        var pending = db.replace(old.memberId());
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER fail_audit BEFORE INSERT ON invite_audit
                    BEGIN SELECT RAISE(ABORT, 'test failure'); END
                    """);
            assertThrows(IllegalStateException.class, () -> db.activate(pending.code(), "B", "b", ""));
            assertTrue(db.active(old));
            assertEquals(pending.inviteId(), db.members().getFirst().inviteId());
            statement.execute("DROP TRIGGER fail_audit");
            assertTrue(db.active(db.activate(pending.code(), "B", "b", "")));
        }
    }

    @Test
    void expiryAndExplicitCancellation() {
        var db = open(0);
        var first = db.create("");
        assertEquals(start.millis() + 86400000, first.expiresAtMs());
        var expired = open(86400);
        assertThrows(InviteDenied.class, () -> expired.activate(first.code(), "i", "k", ""));
        assertEquals("inactive", expired.members().getFirst().status());
        var next = expired.replace(first.memberId());
        assertTrue(expired.cancel(next.inviteId()));
        assertFalse(expired.cancel(next.inviteId()));
        assertThrows(InviteDenied.class, () -> expired.activate(next.code(), "i", "k", ""));
    }

    @Test
    void transferChangesIdentityOnlyAtRedemptionAndPreservesUsage() {
        var db = open(0);
        var first = db.create("transfer");
        var old = db.activate(first.code(), "A", "a", "");
        assertTrue(db.charge(old, 99, 9));
        var superseded = db.replace(old.memberId());
        var next = db.replace(old.memberId());
        assertThrows(InviteDenied.class, () -> db.activate(superseded.code(), "B", "b", ""));
        assertTrue(db.active(old));
        assertEquals("active", db.members().getFirst().status());
        assertEquals(next.inviteId(), db.members().getFirst().inviteId());
        var current = db.activate(next.code(), "B", "b", "");
        assertFalse(db.active(old));
        assertThrows(InviteDenied.class, () -> db.activate(first.code(), "A", "a", ""));
        assertFalse(db.charge(old, 1, 1));
        assertFalse(db.charge(current, 2, 1));
        assertTrue(db.charge(current, 1, 1));
        var pending = db.replace(current.memberId());
        assertFalse(db.revoke(old.deviceId()));
        assertEquals(pending.inviteId(), db.members().getFirst().inviteId());
        assertTrue(db.revoke(current.deviceId()));
        var reopened = open(0);
        assertFalse(reopened.active(current));
        assertThrows(InviteDenied.class, () -> reopened.renew(current.deviceId(), "b"));
        assertThrows(InviteDenied.class, () -> reopened.activate(pending.code(), "C", "c", ""));
        assertEquals("revoked", reopened.members().getFirst().status());
        assertEquals(100, reopened.members().getFirst().voiceMillis());
    }

    @Test
    void chargesCheckIdentityAndBothBudgetsAtomicallyUntilBeijingMidnight() throws Exception {
        var db = open(0);
        var first = db.activate(db.create("").code(), "A", "a", "");
        var second = db.activate(db.create("").code(), "B", "b", "");
        assertFalse(db.charge(new DeviceIdentity(second.memberId(), first.deviceId(), first.version(), "a"), 1, 1));
        assertFalse(db.active(new DeviceIdentity(first.memberId(), first.deviceId(), first.version() + 1, "a")));
        assertFalse(db.charge(first, -1, 0));
        assertEquals(1, race(i -> open(0).charge(first, 80, 8)).stream().filter(Boolean::booleanValue).count());
        assertFalse(db.charge(first, Long.MAX_VALUE, 0));
        assertFalse(db.charge(first, 0, 3));
        assertFalse(db.charge(second, 71, 0));
        assertFalse(db.charge(second, 0, 8));
        assertTrue(db.charge(second, 70, 7));
        assertEquals(7, db.members().getFirst().modelUnits());
        var tomorrow = open(1);
        assertEquals(0, tomorrow.members().getFirst().modelUnits());
        assertEquals(1, race(i -> open(1).charge(i == 0 ? first : second, 100, 10))
                .stream().filter(Boolean::booleanValue).count());
    }

    private static <T> List<T> race(Function<Integer, T> work) throws Exception {
        var latch = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                latch.countDown();
                latch.await();
                return work.apply(0);
            });
            var second = pool.submit(() -> {
                latch.countDown();
                latch.await();
                return work.apply(1);
            });
            return List.of(first.get(), second.get());
        }
    }
}
