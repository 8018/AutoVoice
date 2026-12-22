package com.autovoice.server.app.invite.core;

import com.autovoice.server.app.invite.core.SqliteInviteStore.Db;
import com.autovoice.server.contracts.invite.CostLedger.*;
import com.autovoice.server.contracts.invite.DeviceIdentity;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static com.autovoice.server.contracts.invite.CostLedger.YUAN;

/** All mutations run inside the store's IMMEDIATE transaction, including identity and unit checks. */
final class InviteCosts {
    // A realtime segment also enables separate input transcription. No trustworthy
    // itemized ASR receipt is available. Reserve it in the very same transaction.
    private static final Quote TRANSCRIPTION = new Quote(Service.CHAT_ASR, 50_000_000L, 0);

    private static boolean transcribes(Quote quote) {
        return quote.service() == Service.CHAT_OPEN || quote.service() == Service.CHAT_RENEW;
    }

    private static final long DAILY = 20 * YUAN;
    private static final long TOTAL = 100 * YUAN;
    private static final int[] LEVELS = {50, 80, 90, 100};

    private InviteCosts() {}

    static void initialize(Db db) throws SQLException {
        db.update("""
                CREATE TABLE IF NOT EXISTS invite_cost_cycle (
                  cycle INTEGER PRIMARY KEY, start_day INTEGER NOT NULL, started_ms INTEGER NOT NULL)
                """);
        db.update("INSERT OR IGNORE INTO invite_cost_cycle VALUES(1,?,?)", db.day(), db.now());
        db.update("""
                CREATE TABLE IF NOT EXISTS invite_cost (
                  attempt TEXT PRIMARY KEY, day INTEGER NOT NULL, cycle INTEGER NOT NULL,
                  member TEXT NOT NULL REFERENCES invite_members(member), device TEXT NOT NULL, version INTEGER NOT NULL,
                  service TEXT NOT NULL, reserved_ms INTEGER NOT NULL, units INTEGER NOT NULL, ceiling INTEGER NOT NULL,
                  settled_ms INTEGER, amount INTEGER, estimated INTEGER NOT NULL DEFAULT 0, excess_cycle INTEGER,
                  input INTEGER DEFAULT 0, output INTEGER DEFAULT 0, audio_in INTEGER DEFAULT 0,
                  audio_out INTEGER DEFAULT 0, chars INTEGER DEFAULT 0, calls INTEGER DEFAULT 0, cached INTEGER DEFAULT 0)
                """);
        if (db.one("SELECT 1 FROM pragma_table_info('invite_cost') WHERE name='cached'", r -> true) == null) {
            db.update("ALTER TABLE invite_cost ADD COLUMN cached INTEGER DEFAULT 0");
            db.update("DROP VIEW IF EXISTS invite_cost_lines");
        }
        db.update("CREATE INDEX IF NOT EXISTS cost_day ON invite_cost(day,service)");
        db.update("CREATE INDEX IF NOT EXISTS cost_cycle ON invite_cost(cycle)");
        db.update("CREATE INDEX IF NOT EXISTS cost_excess ON invite_cost(excess_cycle) WHERE excess_cycle IS NOT NULL");
        db.update("""
                CREATE TABLE IF NOT EXISTS invite_invoice (
                  day INTEGER NOT NULL, service TEXT NOT NULL, cycle INTEGER NOT NULL, nanos INTEGER NOT NULL,
                  delta INTEGER NOT NULL DEFAULT 0, frozen INTEGER NOT NULL DEFAULT 0,
                  PRIMARY KEY(day,service))
                """);
        // Monetary adjustments have no attempt or usage counters. Invoice deltas are computed
        // against that service's entire Beijing day, including receipts arriving after reset.
        db.update("""
                CREATE VIEW IF NOT EXISTS invite_cost_lines AS
                SELECT day,cycle,service,member,coalesce(amount,0) settled,
                  CASE WHEN amount IS NULL THEN ceiling ELSE 0 END held,1 attempts,
                  input,output,audio_in,audio_out,chars,calls,cached
                FROM invite_cost
                UNION ALL
                SELECT day,NULL,service,NULL,delta,0,0,0,0,0,0,0,0,0 FROM invite_invoice
                UNION ALL
                SELECT NULL,cycle,service,NULL,max(0,delta-frozen),0,0,0,0,0,0,0,0,0 FROM invite_invoice
                UNION ALL
                SELECT NULL,excess_cycle,service,member,amount-ceiling,0,0,0,0,0,0,0,0,0
                FROM invite_cost WHERE excess_cycle IS NOT NULL
                """);
        db.update("""
                CREATE TABLE IF NOT EXISTS invite_cost_alert (
                  scope TEXT NOT NULL, period INTEGER NOT NULL, level INTEGER NOT NULL, time_ms INTEGER NOT NULL,
                  PRIMARY KEY(scope,period,level))
                """);
    }

    private static long cycle(Db db) throws SQLException {
        return db.one("SELECT max(cycle) FROM invite_cost_cycle", r -> r.getLong(1));
    }

    private static int level(long used, long limit) {
        int level = 0;
        for (int threshold : LEVELS) {
            if (used >= limit / 100 * threshold) level = threshold;
        }
        return level;
    }

    private static boolean overrun(Db db, long cycle) throws SQLException {
        return db.one("""
                SELECT 1 FROM invite_cost WHERE (cycle=? AND amount>ceiling) OR excess_cycle=? LIMIT 1
                """, r -> true, cycle, cycle) != null;
    }

    private static long used(Db db, String scope, long period) throws SQLException {
        // Cap each term for admission only. Even a single exceptional receipt must be
        // recordable alongside other settled charges without overflowing SQLite SUM.
        return db.one("SELECT sum(min(settled,?)),sum(held) FROM invite_cost_lines WHERE " + scope + "=?",
                r -> plus(r.getLong(1), r.getLong(2)), TOTAL, period);
    }

    static boolean admit(Db db, String id, Quote quote) throws SQLException {
        if (id == null || id.length() != 36 || quote == null || quote.ceilingNanos() > DAILY) return false;
        try {
            if (!UUID.fromString(id).toString().equals(id)) return false;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (db.one("SELECT 1 FROM invite_cost WHERE attempt=?", r -> true, id) != null) return false;
        long cycle = cycle(db);
        if (overrun(db, cycle)) return false;
        long today = used(db, "day", db.day());
        long total = used(db, "cycle", cycle);
        long combined = quote.ceilingNanos() + (transcribes(quote) ? TRANSCRIPTION.ceilingNanos() : 0);
        if (today > DAILY - combined || total > TOTAL - combined) return false;
        int level = Math.max(level(today, DAILY), level(total, TOTAL));
        return switch (quote.service()) {
            case CHAT_OPEN -> level < 80;
            case DEEPSEEK, XFYUN_ASR, SAMBERT -> true;
            default -> level < 90;
        };
    }

    static void reserve(Db db, DeviceIdentity id, String attempt, Quote quote) throws SQLException {
        long cycle = cycle(db);
        insert(db, id, attempt, quote, cycle);
        if (transcribes(quote)) insert(db, id, UUID.randomUUID().toString(), TRANSCRIPTION, cycle);
        alert(db, db.day(), cycle);
    }

    private static void insert(Db db, DeviceIdentity id, String attempt, Quote quote, long cycle) throws SQLException {
        db.update("""
                INSERT INTO invite_cost(attempt,day,cycle,member,device,version,service,reserved_ms,units,ceiling)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, attempt, db.day(), cycle, id.memberId(), id.deviceId(), id.version(), quote.service().name(),
                db.now(), quote.modelUnits(), quote.ceilingNanos());
    }

    static void settle(Db db, String attempt, Amount amount) throws SQLException {
        Long day = db.one("SELECT day FROM invite_cost WHERE attempt=? AND settled_ms IS NULL",
                r -> r.getLong(1), attempt);
        if (day == null) return;
        long cycle = cycle(db);
        db.update("""
                UPDATE invite_cost SET amount=?,settled_ms=?,input=?,output=?,audio_in=?,audio_out=?,chars=?,calls=?,cached=?,
                  excess_cycle=CASE WHEN estimated=1 AND ?>ceiling THEN ? END
                WHERE attempt=?
                """, amount.nanos(), db.now(), amount.inputTokens(), amount.outputTokens(), amount.audioIn(),
                amount.audioOut(), amount.chars(), amount.calls(), amount.cachedInputTokens(), amount.nanos(), cycle, attempt);
        reconcile(db, day);
        alert(db, day, cycle);
    }

    private static long estimate(Db db, long day, String service) throws SQLException {
        long total = 0;
        try (var paid = db.prepare("""
                SELECT amount FROM invite_cost WHERE day=? AND service=? AND amount IS NOT NULL
                """, day, service); var charges = paid.executeQuery()) {
            while (charges.next()) total = plus(total, charges.getLong(1));
        }
        return total;
    }

    private static void reconcile(Db db, long day) throws SQLException {
        try (var query = db.prepare("SELECT service,nanos FROM invite_invoice WHERE day=?", day);
             var rows = query.executeQuery()) {
            while (rows.next()) {
                String service = rows.getString(1);
                long delta = Math.max(0, rows.getLong(2) - estimate(db, day, service));
                db.update("UPDATE invite_invoice SET delta=? WHERE day=? AND service=?", delta, day, service);
            }
        }
    }

    static boolean reset(Db db, long expected) throws SQLException {
        if (cycle(db) != expected) return false;
        // Close missing receipts conservatively. A later receipt still revises the original
        // day, and any unreserved excess also blocks the then-current cycle.
        List<Long> days = new ArrayList<>();
        try (var query = db.prepare("SELECT DISTINCT day FROM invite_cost WHERE cycle=? AND amount IS NULL", expected);
             var rows = query.executeQuery()) {
            while (rows.next()) days.add(rows.getLong(1));
        }
        int estimates = db.update("""
                UPDATE invite_cost SET amount=ceiling,estimated=1 WHERE cycle=? AND amount IS NULL
                """, expected);
        db.update("INSERT INTO invite_cost_cycle VALUES(?,?,?)", Math.incrementExact(expected), db.day(), db.now());
        for (long day : days) reconcile(db, day);
        // Same-day invoice edits charge only the incremental difference after reset.
        db.update("UPDATE invite_invoice SET frozen=delta,cycle=? WHERE day=?", expected + 1, db.day());
        db.audit("cost_reset", "", expected + "/" + estimates);
        return true;
    }

    static void invoice(Db db, Invoice invoice) throws SQLException {
        long day = LocalDate.parse(invoice.date()).toEpochDay();
        if (day > db.day() || day < 0 || invoice.nanos() < 0 || invoice.service() == null)
            throw new IllegalArgumentException("Invalid invoice");
        long cycle = db.one("SELECT coalesce(max(cycle),1) FROM invite_cost_cycle WHERE start_day<=?",
                r -> r.getLong(1), day);
        db.update("""
                INSERT INTO invite_invoice(day,service,cycle,nanos) VALUES(?,?,?,?)
                ON CONFLICT(day,service) DO UPDATE SET nanos=excluded.nanos
                """, day, invoice.service().name(), cycle, invoice.nanos());
        reconcile(db, day);
        db.audit("cost_invoice", "", invoice.date() + "/" + invoice.service() + "/" + invoice.nanos());
        alert(db, day, cycle);
    }

    private static void alert(Db db, long day, long cycle) throws SQLException {
        alert(db, "day", day, DAILY);
        alert(db, "cycle", cycle, TOTAL);
    }

    private static void alert(Db db, String scope, long period, long limit) throws SQLException {
        int current = level(used(db, scope, period), limit);
        for (int threshold : LEVELS) {
            if (threshold > current) break;
            db.update("INSERT OR IGNORE INTO invite_cost_alert VALUES(?,?,?,?)",
                    scope, period, threshold, db.now());
        }
    }

    static Summary summary(Db db) throws SQLException {
        long day = db.day();
        long cycle = cycle(db);
        Map<String, Row> services = new TreeMap<>();
        Map<String, Row> members = new TreeMap<>();
        Totals today = collect(db, "day", day, services, members);
        Totals total = collect(db, "cycle", cycle, services, members);
        int level = Math.max(level(plus(today.settledNanos(), today.heldNanos()), DAILY),
                level(plus(total.settledNanos(), total.heldNanos()), TOTAL));
        List<String> alerts = new ArrayList<>();
        try (var query = db.prepare("""
                SELECT scope,level FROM invite_cost_alert
                WHERE (scope='day' AND period=?) OR (scope='cycle' AND period=?) ORDER BY time_ms,level
                """, day, cycle); var r = query.executeQuery()) {
            while (r.next()) {
                alerts.add(("day".equals(r.getString(1)) ? "今日" : "累计") + "预算曾达到 " + r.getInt(2) + "%");
            }
        }
        boolean overrun = overrun(db, cycle);
        if (overrun) alerts.add("结算金额超过预留，已暂停新付费请求");
        List<Invoice> invoices = new ArrayList<>();
        try (var query = db.prepare("SELECT day,service,nanos FROM invite_invoice ORDER BY day DESC,service");
             var r = query.executeQuery()) {
            while (r.next()) {
                invoices.add(new Invoice(LocalDate.ofEpochDay(r.getLong(1)).toString(),
                        Service.valueOf(r.getString(2)), r.getLong(3), estimate(db, r.getLong(1), r.getString(2))));
            }
        }
        return new Summary(LocalDate.ofEpochDay(day).toString(), cycle, DAILY, TOTAL, today, total, level,
                overrun || level == 100, List.copyOf(services.values()), List.copyOf(members.values()),
                List.copyOf(invoices), List.copyOf(alerts));
    }

    private static final Totals ZERO = new Totals(0,0,0,0,0,0,0,0,0);

    private static Totals collect(Db db, String scope, long period, Map<String, Row> services,
                                  Map<String, Row> members) throws SQLException {
        Totals total = ZERO;
        try (var query = db.prepare("SELECT * FROM invite_cost_lines WHERE " + scope + "=?", period);
             var r = query.executeQuery()) {
            while (r.next()) {
                Totals entry = new Totals(r.getLong("settled"), r.getLong("held"), r.getLong("attempts"),
                        r.getLong("input"), r.getLong("output"), r.getLong("audio_in"), r.getLong("audio_out"),
                        r.getLong("chars"), r.getLong("calls"), r.getLong("cached"));
                total = add(total, entry);
                boolean today = scope.equals("day");
                accumulate(services, r.getString("service"), today, entry);
                if (r.getString("member") != null) accumulate(members, r.getString("member"), today, entry);
            }
        }
        return total;
    }

    private static void accumulate(Map<String, Row> rows, String key, boolean today, Totals entry) {
        Row row = rows.getOrDefault(key, new Row(key, ZERO, ZERO));
        rows.put(key, today ? new Row(key, add(row.today(), entry), row.cumulative())
                            : new Row(key, row.today(), add(row.cumulative(), entry)));
    }

    private static Totals add(Totals a, Totals b) {
        return new Totals(plus(a.settledNanos(), b.settledNanos()), plus(a.heldNanos(), b.heldNanos()),
                plus(a.attempts(), b.attempts()), plus(a.inputTokens(), b.inputTokens()),
                plus(a.outputTokens(), b.outputTokens()), plus(a.audioIn(), b.audioIn()),
                plus(a.audioOut(), b.audioOut()), plus(a.chars(), b.chars()), plus(a.calls(), b.calls()),
                plus(a.cachedInputTokens(), b.cachedInputTokens()));
    }

    // Nonnegative values must never wrap and re-open a budget.
    private static long plus(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
