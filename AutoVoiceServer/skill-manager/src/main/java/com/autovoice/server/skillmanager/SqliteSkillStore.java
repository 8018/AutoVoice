package com.autovoice.server.skillmanager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.sqlite.SQLiteConfig.TransactionMode;
import org.sqlite.SQLiteConnection;

/** skill 表 SQLite 存储：短连接 + busy_timeout，模式同 telemetry 存储。 */
public class SqliteSkillStore {

    private final String dbPath;

    private final java.util.function.BooleanSupplier readOnly;

    public SqliteSkillStore(String dbPath) {
        this(dbPath, () -> false);
    }

    SqliteSkillStore(String dbPath, java.util.function.BooleanSupplier readOnly) {
        this.dbPath = dbPath;
        this.readOnly = readOnly;
    }

    public void init() {
        Path p = Path.of(dbPath);
        Path parent = p.toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("skill db dir create failed: " + parent, e);
            }
        }
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS skills ("
                    + "id TEXT PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL DEFAULT '',"
                    + "scope TEXT NOT NULL DEFAULT 'llm',"
                    + "mcp_url TEXT NOT NULL, auth_header TEXT NOT NULL DEFAULT '', auth_value TEXT NOT NULL DEFAULT '',"
                    + "tools_json TEXT NOT NULL DEFAULT '[]', enabled INTEGER NOT NULL DEFAULT 0,"
                    + "updated_at INTEGER NOT NULL)");
            if (!hasColumn(c, "skills", "capabilities")) {
                st.execute("ALTER TABLE skills ADD COLUMN capabilities TEXT");
            }
            if (!hasColumn(c, "skills", "scope")) {
                st.execute("ALTER TABLE skills ADD COLUMN scope TEXT NOT NULL DEFAULT 'llm'");
            }
            st.execute("CREATE TABLE IF NOT EXISTS content_policies ("
                    + "version INTEGER PRIMARY KEY, snapshot TEXT NOT NULL, published_at INTEGER NOT NULL,"
                    + "restored_from INTEGER, word_count INTEGER NOT NULL, semantic_mode TEXT NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS settings ("
                    + "key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        } catch (SQLException e) {
            throw new IllegalStateException("skill schema init failed: " + dbPath, e);
        }
        SkillPlatformSchema.ensure(this);
    }

    static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(" + table + ")");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
            return false;
        }
    }

    private final ThreadLocal<Connection> borrowed = new ThreadLocal<>();

    /** Queries always run on a read-only snapshot. Writers must explicitly reserve a write transaction. */
    <T> T transaction(Supplier<T> work) {
        return transaction(work, true);
    }

    /** Local writes only. BEGIN IMMEDIATE reserves the writer before any reads, even
     * across store instances. A deferred read-to-write upgrade can fail without
     * invoking busy_timeout when the competing writer needs our read lock. */
    <T> T serializedTransaction(Supplier<T> work) {
        return transaction(work, false);
    }

    private <T> T transaction(Supplier<T> work, boolean snapshot) {
        if (borrowed.get() != null) throw new IllegalStateException("nested transaction");
        try (var db = connect()) {
            if (snapshot) {
                try (var sql = db.createStatement()) { sql.execute("PRAGMA query_only=ON"); }
            } else {
                db.unwrap(SQLiteConnection.class).getConnectionConfig().setTransactionMode(TransactionMode.IMMEDIATE);
            }
            db.setAutoCommit(false);
            borrowed.set((Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "close": return null;
                            case "commit", "rollback", "setAutoCommit": throw new SQLException("transaction owned by caller");
                            default:
                                try { return method.invoke(db, args); }
                                catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                        }
                    }));
            try {
                T result = work.get();
                // Xerial commit() immediately starts a second transaction in the same mode.
                db.setAutoCommit(true);
                return result;
            } catch (RuntimeException | Error | SQLException failure) {
                try { db.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            } finally {
                borrowed.remove();
            }
        } catch (SQLException error) {
            throw new IllegalStateException("platform transaction failed", error);
        }
    }

    <T> T withinTransaction(Supplier<T> work) {
        return borrowed.get() == null ? serializedTransaction(work) : work.get();
    }

    void requireTransaction() {
        if (borrowed.get() == null) throw new IllegalStateException("release projection requires a transaction");
    }

    Connection connect() throws SQLException {
        var current = borrowed.get();
        if (current != null) return current;
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            if (readOnly.getAsBoolean()) st.execute("PRAGMA query_only=ON");
        } catch (SQLException | RuntimeException failure) {
            try { c.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
        return c;
    }

    /** enabledOnly=true 时仅返回 enabled=1 的记录（网关拉取路径）。 */
    public List<SkillRecord> findAll(boolean enabledOnly) {
        String sql = enabledOnly
                ? "SELECT * FROM skills WHERE enabled=1 ORDER BY id"
                : "SELECT * FROM skills ORDER BY id";
        List<SkillRecord> out = new ArrayList<>();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(map(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("skill find failed", e);
        }
        return out;
    }

    public SkillRecord findById(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM skills WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("skill findById failed: " + id, e);
        }
    }

    public Optional<String> getSetting(String key) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT value FROM settings WHERE key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString("value")) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("setting get failed: " + key, e);
        }
    }

    public void setSetting(String key, String value) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO settings (key, value) VALUES (?,?)"
                        + " ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("setting set failed: " + key, e);
        }
    }

    void disableCredential(String id) {
        requireTransaction();
        try (var c = connect(); var ps = c.prepareStatement(
                "UPDATE skills SET auth_value='',mcp_url=?,enabled=0 WHERE id=?")) {
            var row = findById(id);
            if (row == null) return;
            ps.setString(1, com.autovoice.server.skillmcp.EndpointCredentials.clean(row.mcpUrl()));
            ps.setString(2, id);
            ps.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("connection disable failed", e); }
    }

    public void upsert(SkillRecord r) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO skills (id, name, description, scope, mcp_url, auth_header, auth_value,"
                        + " tools_json, enabled, updated_at, capabilities) VALUES (?,?,?,?,?,?,?,?,?,?,?)"
                        + " ON CONFLICT(id) DO UPDATE SET name=excluded.name, description=excluded.description,"
                        + " scope=excluded.scope, mcp_url=excluded.mcp_url, auth_header=excluded.auth_header, auth_value=excluded.auth_value,"
                        + " tools_json=excluded.tools_json, enabled=excluded.enabled, updated_at=excluded.updated_at, capabilities=excluded.capabilities")) {
            ps.setString(1, r.id());
            ps.setString(2, r.name());
            ps.setString(3, r.description());
            ps.setString(4, r.scope());
            ps.setString(5, r.mcpUrl());
            ps.setString(6, r.authHeader());
            ps.setString(7, r.authValue());
            ps.setString(8, r.toolsJson());
            ps.setInt(9, r.enabled() ? 1 : 0);
            ps.setLong(10, r.updatedAt());
            ps.setString(11, r.capabilities() == null ? null : String.join(",", r.capabilities()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("skill upsert failed: " + r.id(), e);
        }
    }

    public void delete(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM skills WHERE id=?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("skill delete failed: " + id, e);
        }
    }

    static SkillRecord map(ResultSet rs) throws SQLException {
        return new SkillRecord(rs.getString("id"), rs.getString("name"), rs.getString("description"),
                normalizeScope(rs.getString("scope")),
                rs.getString("mcp_url"), rs.getString("auth_header"), rs.getString("auth_value"),
                rs.getString("tools_json"), rs.getInt("enabled") == 1, rs.getLong("updated_at"),
                capabilities(rs.getString("capabilities")));
    }

    private static List<String> capabilities(String value) {
        // NULL preserves legacy inference. Empty explicitly opts out.
        return value == null ? null : value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    private static String normalizeScope(String scope) {
        return "chat".equals(scope) ? "chat" : "llm";
    }
}
