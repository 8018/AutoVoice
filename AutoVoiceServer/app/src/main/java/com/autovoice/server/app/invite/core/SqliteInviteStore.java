package com.autovoice.server.app.invite.core;

import com.autovoice.server.contracts.cost.DeviceIdentity;
import com.autovoice.server.contracts.invite.InviteDenied;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.invite.DeviceAccess;
import com.autovoice.server.contracts.invite.InviteStore;
import com.autovoice.server.contracts.invite.IssuedInvite;
import com.autovoice.server.contracts.invite.MemberView;
import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

public final class SqliteInviteStore implements InviteStore, DeviceAccess, CostLedger {
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final long DAY = Duration.ofDays(1).toMillis();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String url;
    private final Clock clock;
    private final long memberVoiceMillis;
    private final long memberModelUnits;
    private final long siteVoiceMillis;
    private final long siteModelUnits;
    private final String developerMember;
    private final boolean disableSiteModelLimit;

    public SqliteInviteStore(Path path, Clock clock, long memberVoiceMillis, long memberModelUnits,
                             long siteVoiceMillis, long siteModelUnits) {
        this(path, clock, memberVoiceMillis, memberModelUnits, siteVoiceMillis, siteModelUnits, null, false);
    }

    public SqliteInviteStore(Path path, Clock clock, long memberVoiceMillis, long memberModelUnits,
                             long siteVoiceMillis, long siteModelUnits, UUID developerMember,
                             boolean disableSiteModelLimit) {
        this.developerMember = developerMember == null ? "" : developerMember.toString();
        this.disableSiteModelLimit = disableSiteModelLimit;
        this.clock = Objects.requireNonNull(clock);
        if (memberVoiceMillis <= 0 || memberModelUnits <= 0 || siteVoiceMillis <= 0 || siteModelUnits <= 0) {
            throw new IllegalArgumentException("Invite limits must be positive");
        }
        this.memberVoiceMillis = memberVoiceMillis;
        this.memberModelUnits = memberModelUnits;
        this.siteVoiceMillis = siteVoiceMillis;
        this.siteModelUnits = siteModelUnits;
        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        url = "jdbc:sqlite:" + path.toAbsolutePath();
        transaction(true, db -> {
            db.update("""
                    CREATE TABLE IF NOT EXISTS invite_members (
                      member TEXT PRIMARY KEY, note TEXT NOT NULL, device TEXT UNIQUE, installation TEXT,
                      jkt TEXT, alias TEXT, activated INTEGER, version INTEGER NOT NULL DEFAULT 0,
                      revoked INTEGER NOT NULL DEFAULT 0)
                    """);
            db.update("""
                    CREATE TABLE IF NOT EXISTS invites (
                      id TEXT PRIMARY KEY, member TEXT NOT NULL REFERENCES invite_members(member),
                      digest TEXT NOT NULL UNIQUE, expires INTEGER NOT NULL, redeemed_device TEXT,
                      cancelled INTEGER NOT NULL DEFAULT 0)
                    """);
            db.update("""
                    CREATE UNIQUE INDEX IF NOT EXISTS pending_invite ON invites(member)
                    WHERE cancelled=0 AND redeemed_device IS NULL
                    """);
            // Old UTC buckets cannot be split at Beijing midnight. Preserve the source
            // and count both overlapping days conservatively, only on first upgrade.
            boolean migrate = db.one("""
                    SELECT 1 FROM sqlite_master WHERE type='table' AND name='invite_usage'
                    AND NOT EXISTS(SELECT 1 FROM sqlite_master WHERE name='invite_cost_cycle')
                    """, r -> true) != null;
            if (migrate) db.update("ALTER TABLE invite_usage RENAME TO invite_usage_utc");
            db.update("""
                    CREATE TABLE IF NOT EXISTS invite_usage (
                      day INTEGER NOT NULL, member TEXT NOT NULL REFERENCES invite_members(member),
                      voice INTEGER NOT NULL, model INTEGER NOT NULL, PRIMARY KEY(day, member))
                    """);
            db.update("""
                    CREATE TABLE IF NOT EXISTS invite_audit (
                      time_ms INTEGER NOT NULL, event TEXT NOT NULL, member TEXT NOT NULL, subject TEXT NOT NULL,
                      result TEXT NOT NULL)
                    """);
            if (migrate) {
                long day = db.day();
                db.update("""
                        INSERT INTO invite_usage(day,member,voice,model)
                        SELECT ?,member,sum(voice),sum(model) FROM invite_usage_utc
                        WHERE day BETWEEN ? AND ? GROUP BY member
                        """, day, day - 1, day);
            }
            InviteCosts.initialize(db);
            return null;
        });
    }

    @Override
    public IssuedInvite create(String note) {
        return transaction(true, db -> {
            String member = uuid();
            db.update("INSERT INTO invite_members(member,note) VALUES(?,?)", member, Objects.toString(note, ""));
            return issue(db, member, "create");
        });
    }

    @Override
    public IssuedInvite replace(String memberId) {
        return transaction(true, db -> {
            if (db.one("SELECT member FROM invite_members WHERE member=?", r -> r.getString(1), memberId) == null) {
                throw new InviteDenied("invite_invalid");
            }
            db.cancelPending(memberId);
            return issue(db, memberId, "replace");
        });
    }

    private IssuedInvite issue(Db db, String member, String event) throws SQLException {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        var invite = new IssuedInvite(member, uuid(), code.toString(), db.now + DAY);
        db.update("INSERT INTO invites(id,member,digest,expires) VALUES(?,?,?,?)",
                invite.inviteId(), member, digest(invite.code()), invite.expiresAtMs());
        db.audit(event, member, invite.inviteId());
        return invite;
    }

    private static String digest(String input) {
        String code = Objects.toString(input, "").replace("-", "").replace(" ", "").toUpperCase(Locale.ROOT);
        if (code.length() != 16 || !code.chars().allMatch(c -> ALPHABET.indexOf(c) >= 0)) {
            throw new InviteDenied("invite_invalid");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(code.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public DeviceIdentity activate(String code, String installationId, String jkt, String alias) {
        if (installationId == null || installationId.isBlank() || jkt == null || jkt.isBlank()) {
            throw new InviteDenied("invite_invalid");
        }
        String hash = digest(code);
        return transaction(true, db -> {
            record Redemption(String member, String device) {}
            var redemption = db.one("""
                    SELECT member,redeemed_device FROM invites WHERE digest=? AND cancelled=0 AND expires>?
                    """, r -> new Redemption(r.getString(1), r.getString(2)), hash, db.now);
            if (redemption == null) throw new InviteDenied("invite_invalid");
            String member = redemption.member();
            if (redemption.device() != null) {
                var existing = db.identity(redemption.device(), jkt, installationId);
                if (existing == null) throw new InviteDenied("invite_invalid");
                return existing;
            }
            // Only the current device can authenticate. Replacing it invalidates all old identities.
            String device = uuid();
            db.update("""
                    UPDATE invite_members SET device=?, installation=?, jkt=?, alias=?, activated=?,
                      version=version+1, revoked=0 WHERE member=?
                    """, device, installationId, jkt, Objects.toString(alias, ""), db.now, member);
            if (db.update("""
                    UPDATE invites SET redeemed_device=? WHERE digest=? AND cancelled=0 AND redeemed_device IS NULL
                    """, device, hash) != 1) {
                throw new InviteDenied("invite_invalid");
            }
            db.audit("activate", member, device);
            return db.identity(device, jkt, installationId);
        });
    }

    @Override
    public DeviceIdentity renew(String deviceId, String jkt) {
        return transaction(false, db -> {
            var identity = db.identity(deviceId, jkt, null);
            if (identity == null) throw new InviteDenied("device_revoked");
            return identity;
        });
    }

    @Override
    public boolean active(DeviceIdentity id) {
        return transaction(false, db -> db.active(id));
    }

    @Override
    public boolean cancel(String inviteId) {
        return transaction(true, db -> {
            String member = db.one("""
                    UPDATE invites SET cancelled=1 WHERE id=? AND cancelled=0 AND redeemed_device IS NULL
                      AND expires>? RETURNING member
                    """, r -> r.getString(1), inviteId, db.now);
            if (member == null) return false;
            db.audit("cancel", member, inviteId);
            return true;
        });
    }

    @Override
    public boolean revoke(String deviceId) {
        return transaction(true, db -> {
            String member = db.one("""
                    UPDATE invite_members SET revoked=1, version=version+1 WHERE device=? AND revoked=0
                      RETURNING member
                    """, r -> r.getString(1), deviceId);
            if (member == null) return false;
            db.cancelPending(member);
            db.audit("revoke", member, deviceId);
            return true;
        });
    }

    @Override
    public boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits) {
        if (voiceMillis < 0 || modelUnits < 0) return false;
        return transaction(true, db -> db.active(id) && debit(db, id, voiceMillis, modelUnits));
    }

    @Override
    public boolean reserve(DeviceIdentity id, String attemptId, Quote quote) {
        return transaction(true, db -> {
            if (!db.active(id) || !InviteCosts.admit(db, attemptId, quote)) return false;
            if (!debit(db, id, 0, quote.modelUnits())) return false;
            InviteCosts.reserve(db, id, attemptId, quote);
            return true;
        });
    }

    @Override
    public void settle(String attemptId, Amount amount) {
        transaction(true, db -> {
            InviteCosts.settle(db, attemptId, amount);
            return null;
        });
    }

    @Override
    public Summary costs() {
        return transaction(false, InviteCosts::summary);
    }

    @Override
    public boolean resetCosts(long expectedCycle) {
        return transaction(true, db -> InviteCosts.reset(db, expectedCycle));
    }

    @Override
    public void invoice(Invoice invoice) {
        transaction(true, db -> {
            InviteCosts.invoice(db, invoice);
            return null;
        });
    }

    private boolean debit(Db db, DeviceIdentity id, long voiceMillis, long modelUnits) throws SQLException {
        long day = db.day();
        // Exempt only the personal limits. Keep accounting, cost admission and site voice limits.
        boolean developer = id.memberId().equals(developerMember);
        boolean fits = db.one("""
                SELECT coalesce(sum(voice),0)<=? AND coalesce(sum(model),0)<=?
                  AND coalesce(max(CASE WHEN member=? THEN voice END),0)<=?
                  AND coalesce(max(CASE WHEN member=? THEN model END),0)<=?
                FROM invite_usage WHERE day=?
                """, r -> r.getBoolean(1), siteVoiceMillis - voiceMillis,
                (disableSiteModelLimit ? Long.MAX_VALUE : siteModelUnits) - modelUnits,
                id.memberId(), (developer ? Long.MAX_VALUE : memberVoiceMillis) - voiceMillis,
                id.memberId(), (developer ? Long.MAX_VALUE : memberModelUnits) - modelUnits, day);
        if (!fits) return false;
        db.update("""
                INSERT INTO invite_usage(day,member,voice,model) VALUES(?,?,?,?)
                ON CONFLICT(day,member) DO UPDATE SET voice=voice+excluded.voice, model=model+excluded.model
                """, day, id.memberId(), voiceMillis, modelUnits);
        return true;
    }

    @Override
    public List<MemberView> members() {
        return transaction(false, db -> {
            List<MemberView> rows = new ArrayList<>();
            try (var statement = db.prepare("""
                    SELECT m.member,m.note,coalesce(m.device,''),coalesce(m.alias,''),m.activated,
                      CASE WHEN m.device IS NOT NULL AND m.revoked=0 THEN 'active'
                           WHEN i.id IS NOT NULL THEN 'pending'
                           WHEN m.revoked=1 THEN 'revoked' ELSE 'inactive' END,
                      coalesce(i.id,''),i.expires,u.voice,u.model
                    FROM invite_members m
                    LEFT JOIN invites i ON i.member=m.member AND i.cancelled=0 AND i.redeemed_device IS NULL AND i.expires>?
                    LEFT JOIN invite_usage u ON u.member=m.member AND u.day=?
                    ORDER BY m.rowid DESC
                    """, db.now, db.day());
                 var r = statement.executeQuery()) {
                while (r.next()) {
                    rows.add(new MemberView(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                            r.getLong(5), r.getString(6), r.getString(7), r.getLong(8), r.getLong(9), r.getLong(10)));
                }
            }
            return rows;
        });
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    interface SqlFunction<I, O> {
        O apply(I input) throws SQLException;
    }

    private <T> T transaction(boolean write, SqlFunction<Db, T> operation) {
        // Acquire the writer lock before inspecting state, even across independent store instances.
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(5000);
        if (write) config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        try (var connection = DriverManager.getConnection(url, config.toProperties())) {
            connection.setAutoCommit(false);
            T result = operation.apply(new Db(connection, clock.millis()));
            connection.setAutoCommit(true);
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Invite store unavailable", e);
        }
    }

    record Db(Connection connection, long now) {
        long day() {
            return LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.of("Asia/Shanghai")).toEpochDay();
        }

        PreparedStatement prepare(String sql, Object... values) throws SQLException {
            var statement = connection.prepareStatement(sql);
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        }

        int update(String sql, Object... values) throws SQLException {
            try (var statement = prepare(sql, values)) {
                return statement.executeUpdate();
            }
        }

        <T> T one(String sql, SqlFunction<ResultSet, T> mapper, Object... values) throws SQLException {
            try (var statement = prepare(sql, values); var result = statement.executeQuery()) {
                return result.next() ? mapper.apply(result) : null;
            }
        }

        DeviceIdentity identity(String device, String jkt, String installation) throws SQLException {
            return one("""
                    SELECT member,version FROM invite_members WHERE device=? AND jkt=? AND revoked=0
                      AND (? IS NULL OR installation=?)
                    """, r -> new DeviceIdentity(r.getString(1), device, r.getLong(2), jkt),
                    device, jkt, installation, installation);
        }

        boolean active(DeviceIdentity id) throws SQLException {
            return id != null && id.equals(identity(id.deviceId(), id.jkt(), null));
        }

        void cancelPending(String member) throws SQLException {
            update("UPDATE invites SET cancelled=1 WHERE member=? AND cancelled=0 AND redeemed_device IS NULL", member);
        }

        void audit(String event, String member, String subject) throws SQLException {
            update("INSERT INTO invite_audit(time_ms,event,member,subject,result) VALUES(?,?,?,?,'success')", now, event, member, subject);
        }
    }
}
