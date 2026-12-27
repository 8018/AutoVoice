package com.autovoice.server.skillmanager;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Versioned, repeatable schema for the skill platform V1 objects. */
final class SkillPlatformSchema {
    static final String MIGRATION_NAME = "skill-platform-v1";
    private SkillPlatformSchema() {}

    static void ensure(SqliteSkillStore store) {
        try (var c = store.connect(); var st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_migrations ("
                    + "name TEXT PRIMARY KEY, applied_at INTEGER NOT NULL)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_connections (
                        id TEXT PRIMARY KEY, revision INTEGER NOT NULL, body TEXT NOT NULL,
                        credential_version TEXT NOT NULL DEFAULT '', revoked INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_connection_revisions (
                        id TEXT NOT NULL, revision INTEGER NOT NULL, body TEXT NOT NULL,
                        created_at INTEGER NOT NULL, PRIMARY KEY(id,revision))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_tools (
                        connection_id TEXT NOT NULL, name TEXT NOT NULL, revision INTEGER NOT NULL,
                        body TEXT NOT NULL, content_hash TEXT NOT NULL, created_at INTEGER NOT NULL,
                        PRIMARY KEY(connection_id,name,revision))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_skills (
                        id TEXT NOT NULL, revision INTEGER NOT NULL, body TEXT NOT NULL,
                        content_hash TEXT NOT NULL, created_at INTEGER NOT NULL,
                        PRIMARY KEY(id,revision))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_skill_state (
                        id TEXT PRIMARY KEY, status TEXT NOT NULL DEFAULT 'draft', updated_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_prompts (
                        scope TEXT NOT NULL, revision INTEGER NOT NULL, value TEXT NOT NULL,
                        content_hash TEXT NOT NULL, created_at INTEGER NOT NULL, created_by TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY(scope,revision))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_prompt_candidates (
                        scope TEXT PRIMARY KEY, base_revision INTEGER NOT NULL, value TEXT NOT NULL,
                        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_cases (
                        case_id TEXT NOT NULL, revision INTEGER NOT NULL, body TEXT NOT NULL,
                        content_hash TEXT NOT NULL, created_at INTEGER NOT NULL,
                        PRIMARY KEY(case_id,revision))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_case_state (
                        case_id TEXT PRIMARY KEY, latest_revision INTEGER NOT NULL, archived INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_suites (
                        suite_hash TEXT PRIMARY KEY, created_at INTEGER NOT NULL, parent_hash TEXT)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_candidates (
                        candidate_hash TEXT PRIMARY KEY, base_release_seq INTEGER NOT NULL,
                        base_hash TEXT NOT NULL, manifest_json TEXT NOT NULL, changes_json TEXT NOT NULL,
                        dependency_json TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ready',
                        blockers_json TEXT NOT NULL DEFAULT '[]', created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_tasks (
                        task_id TEXT PRIMARY KEY, parent_task_id TEXT, purpose TEXT NOT NULL,
                        candidate_hash TEXT NOT NULL, baseline_hash TEXT NOT NULL, suite_hash TEXT NOT NULL,
                        plan_json TEXT NOT NULL, status TEXT NOT NULL, diagnostic INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, cancelled INTEGER NOT NULL DEFAULT 0)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_task_items (
                        task_id TEXT NOT NULL, item_id INTEGER NOT NULL, case_id TEXT NOT NULL, arm TEXT NOT NULL,
                        mode TEXT NOT NULL, trial INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'planned',
                        report_seq INTEGER, error TEXT, evidence_hash TEXT,
                        attempts INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(task_id,item_id))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_releases (
                        seq INTEGER PRIMARY KEY AUTOINCREMENT, release_id TEXT NOT NULL UNIQUE,
                        parent_seq INTEGER, base_hash TEXT NOT NULL, candidate_hash TEXT NOT NULL,
                        content_hash TEXT NOT NULL, manifest_json TEXT NOT NULL, status TEXT NOT NULL,
                        rollback_target_seq INTEGER, reason TEXT NOT NULL DEFAULT '',
                        actor TEXT NOT NULL DEFAULT '', session_id TEXT NOT NULL DEFAULT '',
                        idempotency_key TEXT UNIQUE, created_at INTEGER NOT NULL, confirmed_at INTEGER,
                        activated_at INTEGER, updated_at INTEGER NOT NULL, source_candidate_hash TEXT,
                        receipt_version INTEGER NOT NULL DEFAULT 0)
                    """);
            if (!SqliteSkillStore.hasColumn(c, "platform_releases", "receipt_version")) {
                st.execute("ALTER TABLE platform_releases ADD COLUMN receipt_version INTEGER NOT NULL DEFAULT 0");
            }
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_release_targets (
                        release_seq INTEGER NOT NULL, instance_id TEXT NOT NULL, desired_hash TEXT NOT NULL,
                        desired_seq INTEGER NOT NULL, desired_release_id TEXT NOT NULL,
                        state TEXT NOT NULL DEFAULT 'pending', observed_hash TEXT NOT NULL DEFAULT '',
                        observed_seq INTEGER NOT NULL DEFAULT 0, build_sha TEXT NOT NULL DEFAULT '',
                        reason TEXT NOT NULL DEFAULT '', last_observed_at INTEGER NOT NULL DEFAULT 0,
                        ack_seq INTEGER NOT NULL DEFAULT 0, ack_hash TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY(release_seq, instance_id))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_release_events (
                        seq INTEGER PRIMARY KEY AUTOINCREMENT, release_seq INTEGER, type TEXT NOT NULL,
                        actor TEXT NOT NULL DEFAULT '', session_id TEXT NOT NULL DEFAULT '',
                        reason TEXT NOT NULL DEFAULT '', data_json TEXT NOT NULL DEFAULT '{}',
                        created_at INTEGER NOT NULL)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_evidence (
                        task_id TEXT NOT NULL, case_id TEXT NOT NULL, arm TEXT NOT NULL, mode TEXT NOT NULL,
                        trial INTEGER NOT NULL, report_seq INTEGER NOT NULL, candidate_hash TEXT NOT NULL,
                        baseline_hash TEXT NOT NULL, suite_hash TEXT NOT NULL, dependency_hash TEXT NOT NULL,
                        status TEXT NOT NULL, body_hash TEXT NOT NULL, complete INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        PRIMARY KEY(task_id, case_id, arm, mode, trial))
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_run_meta (
                        run_seq INTEGER PRIMARY KEY, task_id TEXT, batch_id TEXT, case_id TEXT, arm TEXT,
                        mode TEXT, trial INTEGER, candidate_hash TEXT, baseline_hash TEXT, suite_hash TEXT,
                        dependency_hash TEXT, complete INTEGER NOT NULL DEFAULT 0, body_hash TEXT,
                        parent_task_id TEXT)
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS platform_chat_validations (
                        candidate_hash TEXT PRIMARY KEY, dependency_hash TEXT NOT NULL,
                        evidence_hash TEXT NOT NULL, created_at INTEGER NOT NULL,
                        summary TEXT NOT NULL DEFAULT '')
                    """);
            st.execute("CREATE TABLE IF NOT EXISTS platform_migration_issues ("
                    + "seq INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, reference TEXT NOT NULL,"
                    + " detail TEXT NOT NULL, created_at INTEGER NOT NULL)");
            if (!applied(c, MIGRATION_NAME)) {
                st.execute("INSERT OR IGNORE INTO schema_migrations(name,applied_at) VALUES('"
                        + MIGRATION_NAME + "'," + System.currentTimeMillis() + ")");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("skill platform schema init failed", e);
        }
    }

    private static boolean applied(Connection c, String name) throws SQLException {
        try (var q = c.prepareStatement("SELECT 1 FROM schema_migrations WHERE name=?")) {
            q.setString(1, name);
            try (var r = q.executeQuery()) { return r.next(); }
        }
    }

    static List<String> tables() {
        return List.of("platform_connections", "platform_connection_revisions", "platform_tools",
                "platform_skills", "platform_skill_state", "platform_prompts", "platform_prompt_candidates",
                "platform_cases", "platform_case_state", "platform_suites", "platform_candidates",
                "platform_tasks", "platform_task_items", "platform_releases", "platform_release_targets",
                "platform_release_events", "platform_evidence", "platform_run_meta", "platform_chat_validations",
                "platform_migration_issues");
    }
}
