package com.autovoice.server.telemetry;

import org.sqlite.SQLiteConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** Open SQLite without write/create flags. A caller resetting query_only still cannot write. */
final class TelemetryReadConnection {
    private TelemetryReadConnection() {}

    static Connection open(String path, int busyTimeoutMs) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(busyTimeoutMs);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path, config.toProperties());
        try (var statement = connection.createStatement()) {
            statement.execute("PRAGMA query_only=ON");
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException error) {
            connection.close();
            throw error;
        }
    }
}
