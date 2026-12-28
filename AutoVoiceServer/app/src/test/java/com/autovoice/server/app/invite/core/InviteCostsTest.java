package com.autovoice.server.app.invite.core;

import com.autovoice.server.contracts.cost.CostLedger.*;
import com.autovoice.server.contracts.cost.DeviceIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.IntPredicate;

import static com.autovoice.server.contracts.cost.CostLedger.Service.*;
import static com.autovoice.server.contracts.cost.CostLedger.YUAN;
import static org.junit.jupiter.api.Assertions.*;

class InviteCostsTest {
    @TempDir Path dir;
    private static final Clock START = Clock.fixed(Instant.parse("2026-01-01T15:59:59Z"), ZoneOffset.UTC);

    private SqliteInviteStore open(long seconds) {
        return new SqliteInviteStore(dir.resolve("db"), Clock.offset(START, Duration.ofSeconds(seconds)),
                100, 10, 150, 15);
    }

    private DeviceIdentity activate(SqliteInviteStore db) {
        return db.activate(db.create("").code(), uuid(), "key", "");
    }

    private static String uuid() { return UUID.randomUUID().toString(); }

    private static Amount receipt(long nanos) { return new Amount(nanos, 1, 2, 3, 4, 5, 6); }

    @Test void developerBypassesPersonalLimitsButStillSharesVoiceAndCostCaps() {
        var initial = open(0);
        var dev = activate(initial);
        var normal = initial.activate(initial.create("normal").code(), uuid(), "other-key", "");
        assertTrue(initial.charge(dev, 100, 10));
        assertFalse(initial.charge(dev, 1, 1));
        var db = new SqliteInviteStore(dir.resolve("db"), START, 100, 10, 150, 15,
                UUID.fromString(dev.memberId()), true);
        assertTrue(db.charge(dev, 50, 20));
        assertFalse(db.charge(dev, 1, 0));
        assertTrue(db.charge(normal, 0, 10));
        assertFalse(db.charge(normal, 0, 1));
        assertTrue(db.reserve(dev, uuid(), new Quote(DEEPSEEK, 20 * YUAN, 1)));
        assertFalse(db.reserve(dev, uuid(), new Quote(DEEPSEEK, YUAN, 1)));
        assertEquals(31, db.members().stream().filter(m -> m.modelUnits() > 10).findFirst().orElseThrow().modelUnits());
        assertTrue(db.revoke(dev.deviceId()));
        assertFalse(db.charge(dev, 0, 1));
    }

    @Test void duplicateAndLateReceiptsSurviveRestartReplacementAndRevocation() {
        var db = open(0);
        var owner = activate(db);
        String id = uuid();
        Quote quote = new Quote(DEEPSEEK, YUAN, 1);
        assertTrue(db.reserve(owner, id, quote));
        assertFalse(db.reserve(owner, id, quote));
        assertFalse(db.reserve(owner, "invalid", quote));
        assertEquals(1, db.members().getFirst().modelUnits());
        var next = db.activate(db.replace(owner.memberId()).code(), uuid(), "new-key", "");
        assertFalse(db.reserve(owner, uuid(), quote));
        assertTrue(db.revoke(next.deviceId()));
        var tomorrow = open(1);
        assertEquals("2026-01-02", tomorrow.costs().date());
        assertEquals(0, tomorrow.costs().today().heldNanos());
        assertEquals(YUAN, tomorrow.costs().cumulative().heldNanos());
        tomorrow.settle(id, receipt(33));
        tomorrow.settle(id, receipt(100));
        var summary = open(1).costs();
        assertEquals(new Totals(33, 0, 1, 1, 2, 3, 4, 5, 6), summary.cumulative());
        assertEquals(0, summary.today().settledNanos());
        assertEquals(owner.memberId(), summary.members().getFirst().key());
        assertEquals("DEEPSEEK", summary.services().getFirst().key());
        assertEquals(summary.cumulative(), summary.services().getFirst().cumulative());
    }

    @Test void bothQuotaChecksAndFailedWritesAreAtomic() throws Exception {
        var db = open(0);
        var owner = activate(db);
        var second = activate(db);
        var quote = new Quote(MCP, 1, 1);
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var sql = conn.createStatement()) {
            sql.execute("CREATE TRIGGER fail_cost AFTER INSERT ON invite_cost BEGIN SELECT RAISE(ABORT,'fail'); END");
            assertThrows(IllegalStateException.class, () -> db.reserve(owner, uuid(), quote));
            assertEquals(0, db.costs().cumulative().attempts());
            assertEquals(0, db.members().getLast().modelUnits());
            sql.execute("DROP TRIGGER fail_cost");
        }
        assertTrue(db.charge(owner, 1, 10));
        assertFalse(db.reserve(owner, uuid(), quote));
        assertTrue(db.charge(second, 1, 5));
        assertFalse(db.reserve(second, uuid(), quote));
        assertEquals(0, db.costs().today().heldNanos());
    }

    @Test void realtimeAndTranscriptionShareOneAdmission() {
        var db = open(0);
        var owner = activate(db);
        assertTrue(db.reserve(owner, uuid(), new Quote(DEEPSEEK, 15 * YUAN, 1)));
        assertFalse(db.reserve(owner, uuid(), new Quote(CHAT_OPEN, 5 * YUAN, 1)));
        assertEquals(1, db.members().getFirst().modelUnits());
        assertEquals(1, db.costs().today().attempts());
        String attempt = uuid();
        assertTrue(db.reserve(owner, attempt, new Quote(CHAT_OPEN, 4_950_000_000L, 1)));
        assertTrue(db.costs().blocked());
        db.settle(attempt, receipt(YUAN));
        assertEquals(15_050_000_000L, db.costs().today().heldNanos());
        assertEquals(2, db.members().getFirst().modelUnits());
        assertEquals(50_000_000L, db.costs().services().stream()
                .filter(r -> r.key().equals("CHAT_ASR")).findFirst().orElseThrow().today().heldNanos());
    }

    @Test void thresholdsAndConcurrentLastNanoAcrossIndependentStores() throws Exception {
        var db = open(0);
        var owner = activate(db);
        assertFalse(db.reserve(owner, uuid(), new Quote(DEEPSEEK, Long.MAX_VALUE, 1)));
        assertTrue(db.reserve(owner, uuid(), new Quote(CHAT_OPEN, 10 * YUAN - 50_000_000L, 1)));
        assertEquals(50, db.costs().level());
        assertTrue(db.reserve(owner, uuid(), new Quote(CHAT_OPEN, 6 * YUAN - 50_000_000L, 1)));
        assertEquals(80, db.costs().level());
        assertFalse(db.reserve(owner, uuid(), new Quote(CHAT_OPEN, 1, 1)));
        assertTrue(db.reserve(owner, uuid(), new Quote(CHAT_RENEW, 2 * YUAN - 50_000_000L, 0)));
        assertEquals(90, db.costs().level());
        assertFalse(db.reserve(owner, uuid(), new Quote(CHAT_RENEW, 1, 0)));
        assertFalse(db.reserve(owner, uuid(), new Quote(AMAP, 1, 1)));
        assertTrue(db.reserve(owner, uuid(), new Quote(XFYUN_ASR, YUAN, 1)));
        assertTrue(db.reserve(owner, uuid(), new Quote(SAMBERT, YUAN - 1, 1)));
        race(i -> open(0).reserve(owner, uuid(), new Quote(DEEPSEEK, 1, 1)));
        assertEquals(5, db.members().getFirst().modelUnits());
        assertTrue(db.costs().blocked());
        assertEquals(100, db.costs().level());
        assertEquals(4, db.costs().alerts().size());
        assertEquals(20 * YUAN, db.costs().today().heldNanos());
        assertFalse(db.reserve(owner, uuid(), new Quote(DEEPSEEK, 1, 1)));
    }

    private static void race(IntPredicate action) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { start.await(); return action.test(0); });
            var second = pool.submit(() -> { start.await(); return action.test(1); });
            assertNotEquals(first.get(), second.get());
        }
    }

    @Test void cumulativeLimitAndAuditedResetKeepDayAndAccountForLateExcess() throws Exception {
        var owner = activate(open(0));
        String id = uuid();
        for (int i = 0; i < 5; i++) {
            var db = open(i * 86400L);
            assertTrue(db.reserve(owner, i == 4 ? id : uuid(), new Quote(DEEPSEEK, 20 * YUAN, 1)));
        }
        var db = open(4 * 86400L);
        assertEquals(100 * YUAN, db.costs().cumulative().heldNanos());
        assertFalse(open(5 * 86400L).reserve(owner, uuid(), new Quote(DEEPSEEK, 1, 1)));
        long cycle = db.costs().cycle();
        race(i -> open(4 * 86400L).resetCosts(cycle));
        assertFalse(db.resetCosts(cycle));
        assertTrue(db.costs().blocked());
        assertEquals(20 * YUAN, db.costs().today().settledNanos());
        assertEquals(0, db.costs().cumulative().heldNanos());
        var tomorrow = open(5 * 86400L);
        assertFalse(tomorrow.costs().blocked());
        tomorrow.settle(id, receipt(20 * YUAN + 1));
        assertEquals(1, tomorrow.costs().cumulative().settledNanos());
        assertEquals(20 * YUAN + 1, db.costs().today().settledNanos());
        assertTrue(tomorrow.costs().blocked());
        assertFalse(tomorrow.reserve(owner, uuid(), new Quote(DEEPSEEK, 1, 1)));
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var sql = conn.createStatement();
             var rows = sql.executeQuery("SELECT count(*) FROM invite_audit WHERE event='cost_reset'")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getLong(1));
        }
    }

    @Test void invoiceAdjustsOnlyItsServiceAndNeverCancelsUnsettledReservations() {
        var db = open(0);
        var owner = activate(db);
        String id = uuid();
        assertTrue(db.reserve(owner, id, new Quote(DEEPSEEK, 2 * YUAN, 1)));
        var invoice = new Invoice("2026-01-01", DEEPSEEK, 18 * YUAN);
        db.invoice(invoice);
        db.invoice(invoice);
        assertEquals(1, db.costs().invoices().size());
        assertTrue(db.costs().blocked());
        db.settle(id, receipt(YUAN));
        assertEquals(18 * YUAN, db.costs().today().settledNanos());
        assertEquals(YUAN, db.costs().invoices().getFirst().estimatedNanos());
        assertEquals(18 * YUAN, db.costs().invoices().getFirst().nanos());
        assertFalse(db.costs().blocked());
        db.invoice(new Invoice("2026-01-01", DEEPSEEK, 0));
        db.invoice(new Invoice("2026-01-01", AMAP, 2 * YUAN));
        assertEquals(3 * YUAN, db.costs().today().settledNanos());
        assertEquals(YUAN, db.costs().members().getFirst().today().settledNanos());
        assertThrows(IllegalArgumentException.class, () -> db.invoice(new Invoice("2026-01-02", AMAP, 1)));
        assertThrows(IllegalArgumentException.class, () -> db.invoice(new Invoice("2026-01-01", AMAP, -1)));
    }

    @Test void resetFreezesTheExistingSameDayInvoiceAdjustmentOnly() {
        var db = open(0);
        var owner = activate(db);
        String id = uuid();
        assertTrue(db.reserve(owner, id, new Quote(DEEPSEEK, 2 * YUAN, 1)));
        var invoice = new Invoice("2026-01-01", DEEPSEEK, 10 * YUAN);
        db.invoice(invoice);
        assertTrue(db.resetCosts(db.costs().cycle()));
        db.invoice(invoice);
        assertEquals(10 * YUAN, db.costs().today().settledNanos());
        assertEquals(0, db.costs().cumulative().settledNanos());
        db.invoice(new Invoice("2026-01-01", DEEPSEEK, 11 * YUAN));
        assertEquals(YUAN, db.costs().cumulative().settledNanos());
        assertEquals(11 * YUAN, db.costs().today().settledNanos());
    }

    @Test void exceptionalAmountsRemainRecordedAndNeverWrap() {
        var db = open(0);
        var owner = activate(db);
        String first = uuid();
        String second = uuid();
        assertTrue(db.reserve(owner, first, new Quote(MCP, 1, 1)));
        assertTrue(db.reserve(owner, second, new Quote(MCP, 1, 1)));
        db.invoice(new Invoice("2026-01-01", MCP, Long.MAX_VALUE));
        db.settle(first, receipt(2));
        db.settle(second, receipt(Long.MAX_VALUE));
        var summary = db.costs();
        assertEquals(Long.MAX_VALUE, summary.today().settledNanos());
        assertEquals(0, summary.today().heldNanos());
        assertEquals(12, summary.today().calls());
        assertTrue(summary.blocked());
        assertFalse(db.reserve(owner, uuid(), new Quote(DEEPSEEK, 1, 1)));
    }

    @Test void utcUpgradeCountsBothOverlappingBucketsOnceAndDoesNotResetAtUtcMidnight() throws Exception {
        var owner = activate(open(0));
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var sql = conn.createStatement()) {
            sql.execute("DROP TABLE invite_cost_cycle");
            sql.execute("""
                    INSERT INTO invite_usage SELECT CAST(strftime('%s','2026-01-01') AS INTEGER)/86400,member,40,4
                    FROM invite_members
                    """);
            sql.execute("INSERT INTO invite_usage SELECT day+1,member,50,5 FROM invite_usage");
        }
        var db = open(8 * 3600 + 1);
        assertEquals(90, db.members().getFirst().voiceMillis());
        assertTrue(db.charge(owner, 10, 1));
        assertEquals(10, open(8 * 3600 + 2).members().getFirst().modelUnits());
        assertFalse(open(8 * 3600 + 2).charge(owner, 1, 0));
        assertTrue(open(86401).charge(owner, 100, 10));
        assertFalse(open(86401 + 8 * 3600).charge(owner, 1, 0));
    }

    @Test void sameAttemptCannotDebitTwiceAndAnInterruptedAttemptStaysHeld() throws Exception {
        var db = open(0);
        var owner = activate(db);
        String attempt = uuid();
        var quote = new Quote(DEEPSEEK, 100_000, 1);
        race(i -> open(0).reserve(owner, attempt, quote));
        assertTrue(db.reserve(owner, uuid(), quote));
        assertEquals(2, db.members().getFirst().modelUnits());
        assertEquals(200_000, db.costs().today().heldNanos());
        db.settle(attempt, receipt(36_160));
        open(0).settle(attempt, receipt(44_000));
        assertEquals(new Totals(36_160, 100_000, 2, 1, 2, 3, 4, 5, 6), open(0).costs().today());
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("db"));
             var query = connection.createStatement();
             var rows = query.executeQuery("SELECT attempt,amount,ceiling,units FROM invite_cost ORDER BY amount DESC")) {
            assertTrue(rows.next());
            assertEquals(attempt, rows.getString("attempt"));
            assertEquals(36_160, rows.getLong("amount"));
            assertEquals(1, rows.getInt("units"));
            assertTrue(rows.next());
            assertNull(rows.getObject("amount"));
            assertEquals(100_000, rows.getLong("ceiling"));
            assertFalse(rows.next());
        }
    }
}
