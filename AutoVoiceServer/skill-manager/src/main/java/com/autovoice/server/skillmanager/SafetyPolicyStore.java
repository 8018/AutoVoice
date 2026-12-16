package com.autovoice.server.skillmanager;

import com.autovoice.server.safety.SafetyPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Repository;

/** Append-only policy log. Version zero is the immutable factory policy. */
@Repository
public class SafetyPolicyStore {
    private final SqliteSkillStore db;
    private final ObjectMapper json;
    public record Revision(long version, long publishedAt, Long restoredFrom, int wordCount, String semanticMode) {}
    public record Workspace(SafetyPolicy policy, List<Revision> history) {}
    public static class Conflict extends RuntimeException {}

    public SafetyPolicyStore(SqliteSkillStore db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public SafetyPolicy current() {
        return read(null);
    }

    public SafetyPolicy read(Long version) {
        if (version != null && version == 0) return SafetyPolicy.defaults();
        String selector = version == null ? "ORDER BY version DESC LIMIT 1" : "WHERE version=?";
        try (var c = db.connect(); var query = c.prepareStatement("SELECT snapshot FROM content_policies " + selector)) {
            if (version != null) query.setLong(1, version);
            try (var rows = query.executeQuery()) {
                if (rows.next()) return SafetyPolicy.parse(json.readTree(rows.getString(1)));
                if (version == null) return SafetyPolicy.defaults();
                throw new IllegalArgumentException("unknown revision");
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("cannot read policy");
        }
    }

    public Workspace workspace() {
        var policy = current();
        var history = new ArrayList<Revision>();
        try (var c = db.connect(); var query = c.prepareStatement("""
                SELECT version, published_at, restored_from, word_count, semantic_mode
                FROM content_policies WHERE version<=? ORDER BY version DESC LIMIT 20
                """)) {
            query.setLong(1, policy.version());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    long source = rows.getLong(3);
                    Long restored = rows.wasNull() ? null : source;
                    history.add(new Revision(rows.getLong(1), rows.getLong(2), restored,
                            rows.getInt(4), rows.getString(5)));
                }
            }
            return new Workspace(policy, history);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read revision history");
        }
    }

    public Workspace publish(long expected, SafetyPolicy draft, Long restoredFrom) {
        if (expected < 0 || expected == Long.MAX_VALUE) throw new IllegalArgumentException("invalid version");
        var next = new SafetyPolicy(expected + 1, draft.semanticMode(), draft.words());
        // The version comparison and insert are one SQLite write, including across JVMs.
        try (var c = db.connect(); var insert = c.prepareStatement("""
                INSERT INTO content_policies(version,snapshot,published_at,restored_from,word_count,semantic_mode)
                SELECT ?,?,?,?,?,? WHERE COALESCE((SELECT MAX(version) FROM content_policies),0)=?
                """)) {
            insert.setLong(1, next.version());
            insert.setString(2, json.writeValueAsString(next));
            insert.setLong(3, System.currentTimeMillis());
            insert.setObject(4, restoredFrom);
            insert.setInt(5, next.words().size());
            insert.setString(6, next.semanticMode().name());
            insert.setLong(7, expected);
            if (insert.executeUpdate() != 1) throw new Conflict();
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("cannot save policy");
        }
        return workspace();
    }
}
