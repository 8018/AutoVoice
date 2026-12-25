package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.*;
import java.util.*;

/** SQLite persistence for unified platform V1 objects. All writes are append-only revisions. */
final class SkillPlatformStore {
    private final SqliteSkillStore store;
    private final java.util.function.LongSupplier clock;

    SkillPlatformStore(SqliteSkillStore store) { this(store, System::currentTimeMillis); }
    SkillPlatformStore(SqliteSkillStore store, java.util.function.LongSupplier clock) {
        this.store = store;
        this.clock = clock;
    }

    SqliteSkillStore legacy() { return store; }

    private static Long nullableLong(ResultSet r, String column) throws SQLException {
        Object value = r.getObject(column);
        return value == null ? null : ((Number) value).longValue();
    }

    static JsonNode readJson(String text) {
        try { return JSON.readTree(text); }
        catch (IOException error) { throw new IllegalStateException("invalid stored json", error); }
    }

    // ---------- migration ----------

    boolean migrated() {
        return store.getSetting("platform_migration_v1").isPresent();
    }

    void markMigrated(MigrationReport report) {
        store.setSetting("platform_migration_v1", canonical(report));
    }

    MigrationReport migrationReport() {
        return store.getSetting("platform_migration_v1")
                .map(text -> parseMigration(text)).orElse(null);
    }

    private MigrationReport parseMigration(String text) {
        try { return JSON.readValue(text, MigrationReport.class); }
        catch (IOException e) { throw new IllegalStateException("invalid migration report", e); }
    }

    void replaceMigrationIssues(List<MigrationIssue> issues) {
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var d = c.prepareStatement("DELETE FROM platform_migration_issues")) { d.executeUpdate(); }
            try (var q = c.prepareStatement("INSERT INTO platform_migration_issues(kind,reference,detail,created_at) VALUES(?,?,?,?)")) {
                for (var issue : issues) {
                    q.setString(1, issue.kind()); q.setString(2, issue.reference()); q.setString(3, issue.detail());
                    q.setLong(4, clock.getAsLong()); q.addBatch();
                }
                q.executeBatch();
            }
            c.commit();
        } catch (SQLException e) { throw new IllegalStateException("cannot store migration issues", e); }
    }

    List<MigrationIssue> migrationIssues() {
        var list = new ArrayList<MigrationIssue>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT kind,reference,detail FROM platform_migration_issues ORDER BY seq");
             var r = q.executeQuery()) {
            while (r.next()) list.add(new MigrationIssue(r.getString(1), r.getString(2), r.getString(3)));
        } catch (SQLException e) { throw new IllegalStateException("cannot read migration issues", e); }
        return list;
    }

    // ---------- connections ----------

    ConnectionRevision connection(String id) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_connections WHERE id=?")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) {
                return r.next() ? parseConnection(r.getString(1)) : null;
            }
        } catch (SQLException e) { throw new IllegalStateException("connection read failed", e); }
    }

    private ConnectionRevision parseConnection(String body) {
        try { return JSON.readValue(body, ConnectionRevision.class); }
        catch (IOException e) { throw new IllegalStateException("invalid connection body", e); }
    }

    ConnectionRevision connectionRevision(String id, int revision) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_connection_revisions WHERE id=? AND revision=?")) {
            q.setString(1, id); q.setInt(2, revision);
            try (var r = q.executeQuery()) { return r.next() ? parseConnection(r.getString(1)) : null; }
        } catch (SQLException e) { throw new IllegalStateException("connection revision read failed", e); }
    }

    List<ConnectionRevision> connections() {
        var list = new ArrayList<ConnectionRevision>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT body FROM platform_connections ORDER BY id")) {
            while (r.next()) list.add(parseConnection(r.getString(1)));
        } catch (SQLException e) { throw new IllegalStateException("connections read failed", e); }
        return list;
    }

    /** Stores a revision if absent; never creates two revisions for identical content. */
    int appendConnectionRevision(ConnectionRevision revision) {
        var current = connection(revision.id());
        if (current != null && current.revision() == revision.revision()
                && current.withoutSecret().equals(revision.withoutSecret())
                && current.authValue().equals(revision.authValue())) return revision.revision();
        int next = current == null ? Math.max(1, revision.revision()) : current.revision() + 1;
        var saved = new ConnectionRevision(revision.id(), next, revision.name(), revision.description(),
                revision.scope(), revision.mcpUrl(), revision.authHeader(), revision.authValue(),
                revision.toolsJson(), revision.enabled(), revision.capabilities(), revision.revoked(),
                revision.credentialDigest());
        long now = clock.getAsLong();
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement("INSERT OR IGNORE INTO platform_connection_revisions(id,revision,body,created_at) VALUES(?,?,?,?)")) {
                q.setString(1, saved.id()); q.setInt(2, saved.revision()); q.setString(3, canonical(saved));
                q.setLong(4, now); q.executeUpdate();
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_connections(id,revision,body,credential_version,revoked,updated_at)
                    VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET revision=excluded.revision,
                    body=excluded.body, credential_version=excluded.credential_version,
                    revoked=excluded.revoked, updated_at=excluded.updated_at
                    """)) {
                q.setString(1, saved.id()); q.setInt(2, saved.revision()); q.setString(3, canonical(saved));
                q.setString(4, saved.credentialVersion()); q.setInt(5, saved.revoked() ? 1 : 0); q.setLong(6, now);
                q.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) { throw new IllegalStateException("connection save failed", e); }
        return next;
    }

    ConnectionRevision setConnectionRevoked(String id, boolean revoked) {
        var current = connection(id);
        if (current == null) return null;
        // Revocation rotates/erases the stored credential reference so rollback cannot restore it.
        var next = new ConnectionRevision(current.id(), current.revision(), current.name(), current.description(),
                current.scope(), current.mcpUrl(), current.authHeader(), revoked ? "" : current.authValue(),
                current.toolsJson(), current.enabled(), current.capabilities(), revoked,
                revoked ? RuntimeManifest.sha256("revoked:" + current.credentialVersion() + ":" + clock.getAsLong())
                        : current.credentialDigest());
        appendConnectionRevision(next);
        return connection(id);
    }

    // ---------- tools ----------

    ToolRevision tool(String connectionId, String name, int revision) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_tools WHERE connection_id=? AND name=? AND revision=?")) {
            q.setString(1, connectionId); q.setString(2, name); q.setInt(3, revision);
            try (var r = q.executeQuery()) { return r.next() ? parseTool(r.getString(1)) : null; }
        } catch (SQLException e) { throw new IllegalStateException("tool read failed", e); }
    }

    private ToolRevision parseTool(String body) {
        try { return JSON.readValue(body, ToolRevision.class); }
        catch (IOException e) { throw new IllegalStateException("invalid tool body", e); }
    }

    List<ToolRevision> latestTools() {
        var list = new ArrayList<ToolRevision>();
        try (var c = store.connect(); var st = c.createStatement(); var r = st.executeQuery("""
                SELECT t.body FROM platform_tools t JOIN (
                    SELECT connection_id,name,MAX(revision) revision FROM platform_tools GROUP BY connection_id,name
                ) m ON t.connection_id=m.connection_id AND t.name=m.name AND t.revision=m.revision
                ORDER BY t.connection_id,t.name
                """)) {
            while (r.next()) list.add(parseTool(r.getString(1)));
        } catch (SQLException e) { throw new IllegalStateException("tools read failed", e); }
        return list;
    }

    List<ToolRevision> toolsForConnection(String connectionId) {
        var list = new ArrayList<ToolRevision>();
        try (var c = store.connect(); var q = c.prepareStatement("""
                SELECT t.body FROM platform_tools t JOIN (
                    SELECT name,MAX(revision) revision FROM platform_tools WHERE connection_id=? GROUP BY name
                ) m ON t.name=m.name AND t.revision=m.revision WHERE t.connection_id=? ORDER BY t.name
                """)) {
            q.setString(1, connectionId); q.setString(2, connectionId);
            try (var r = q.executeQuery()) { while (r.next()) list.add(parseTool(r.getString(1))); }
        } catch (SQLException e) { throw new IllegalStateException("connection tools read failed", e); }
        return list;
    }

    List<ToolRevision> allToolRevisions(String connectionId, String name) {
        var list = new ArrayList<ToolRevision>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_tools WHERE connection_id=? AND name=? ORDER BY revision")) {
            q.setString(1, connectionId); q.setString(2, name);
            try (var r = q.executeQuery()) { while (r.next()) list.add(parseTool(r.getString(1))); }
        } catch (SQLException e) { throw new IllegalStateException("tool history read failed", e); }
        return list;
    }

    /** Appends a new tool revision only when description/schema/traits changed. */
    ToolRevision appendToolRevision(String connectionId, String name, String description, JsonNode schema,
                                    boolean readOnly, boolean parallelSafe, boolean cacheSuccess,
                                    boolean approvedOperation, int connectionRevision, String status) {
        var latest = toolsForConnection(connectionId).stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        var candidate = new ToolRevision(connectionId, name,
                latest == null ? 1 : latest.revision() + 1, description, schema, readOnly, parallelSafe,
                cacheSuccess, approvedOperation, connectionRevision, status == null ? "active" : status);
        if (latest != null && latest.contentHash().equals(candidate.contentHash())) return latest;
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT INTO platform_tools(connection_id,name,revision,body,content_hash,created_at) VALUES(?,?,?,?,?,?)")) {
            q.setString(1, connectionId); q.setString(2, name); q.setInt(3, candidate.revision());
            q.setString(4, canonical(candidate)); q.setString(5, candidate.contentHash());
            q.setLong(6, clock.getAsLong()); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("tool save failed", e); }
        return candidate;
    }

    // ---------- skills ----------

    SkillRevision skill(String id, int revision) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_skills WHERE id=? AND revision=?")) {
            q.setString(1, id); q.setInt(2, revision);
            try (var r = q.executeQuery()) { return r.next() ? parseSkill(r.getString(1)) : null; }
        } catch (SQLException e) { throw new IllegalStateException("skill read failed", e); }
    }

    private SkillRevision parseSkill(String body) {
        try { return JSON.readValue(body, SkillRevision.class); }
        catch (IOException e) { throw new IllegalStateException("invalid skill body", e); }
    }

    SkillRevision latestSkill(String id) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_skills WHERE id=? ORDER BY revision DESC LIMIT 1")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) { return r.next() ? parseSkill(r.getString(1)) : null; }
        } catch (SQLException e) { throw new IllegalStateException("skill latest read failed", e); }
    }

    List<SkillRevision> latestSkills() {
        var list = new ArrayList<SkillRevision>();
        try (var c = store.connect(); var st = c.createStatement(); var r = st.executeQuery("""
                SELECT s.body FROM platform_skills s JOIN (
                    SELECT id, MAX(revision) revision FROM platform_skills GROUP BY id
                ) m ON s.id=m.id AND s.revision=m.revision ORDER BY s.id
                """)) {
            while (r.next()) list.add(parseSkill(r.getString(1)));
        } catch (SQLException e) { throw new IllegalStateException("skills read failed", e); }
        return list;
    }

    List<SkillRevision> skillRevisions(String id) {
        var list = new ArrayList<SkillRevision>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_skills WHERE id=? ORDER BY revision")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) { while (r.next()) list.add(parseSkill(r.getString(1))); }
        } catch (SQLException e) { throw new IllegalStateException("skill revisions read failed", e); }
        return list;
    }

    SkillRevision appendSkillRevision(SkillRevision body) {
        var latest = latestSkill(body.id());
        int next = latest == null ? Math.max(1, body.revision()) : latest.revision() + 1;
        var saved = new SkillRevision(body.id(), next, body.range(), body.name().trim(), body.description(),
                body.instructions(), body.bindings(), body.builtin(), body.examples(), body.scope(),
                body.bindingIssues(), body.routing());
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement(
                    "INSERT INTO platform_skills(id,revision,body,content_hash,created_at) VALUES(?,?,?,?,?)")) {
                q.setString(1, saved.id()); q.setInt(2, saved.revision()); q.setString(3, canonical(saved));
                q.setString(4, saved.contentHash()); q.setLong(5, clock.getAsLong()); q.executeUpdate();
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_skill_state(id,status,updated_at) VALUES(?,?,?)
                    ON CONFLICT(id) DO NOTHING
                    """)) {
                q.setString(1, saved.id()); q.setString(2, "draft"); q.setLong(3, clock.getAsLong());
                q.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) { throw new IllegalStateException("skill save failed", e); }
        return saved;
    }

    void insertSkillRevisionIfAbsent(SkillRevision body) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT OR IGNORE INTO platform_skills(id,revision,body,content_hash,created_at) VALUES(?,?,?,?,?)")) {
            q.setString(1, body.id()); q.setInt(2, body.revision()); q.setString(3, canonical(body));
            q.setString(4, body.contentHash()); q.setLong(5, clock.getAsLong()); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("skill migration save failed", e); }
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT OR IGNORE INTO platform_skill_state(id,status,updated_at) VALUES(?,?,?)")) {
            q.setString(1, body.id()); q.setString(2, "draft"); q.setLong(3, clock.getAsLong()); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("skill state migration failed", e); }
    }

    String skillStatus(String id) {
        try (var c = store.connect(); var q = c.prepareStatement("SELECT status FROM platform_skill_state WHERE id=?")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) { return r.next() ? r.getString(1) : "draft"; }
        } catch (SQLException e) { throw new IllegalStateException("skill status read failed", e); }
    }

    Map<String,String> skillStatuses() {
        var map = new LinkedHashMap<String,String>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT id,status FROM platform_skill_state ORDER BY id")) {
            while (r.next()) map.put(r.getString(1), r.getString(2));
        } catch (SQLException e) { throw new IllegalStateException("skill statuses read failed", e); }
        return map;
    }

    void setSkillStatus(String id, String status) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT INTO platform_skill_state(id,status,updated_at) VALUES(?,?,?)
                ON CONFLICT(id) DO UPDATE SET status=excluded.status, updated_at=excluded.updated_at
                """)) {
            q.setString(1, id); q.setString(2, status); q.setLong(3, clock.getAsLong()); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("skill status save failed", e); }
    }

    // ---------- prompts ----------

    List<Map<String,Object>> promptRevisions(String scope) {
        var list = new ArrayList<Map<String,Object>>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT revision,value,content_hash,created_at,created_by FROM platform_prompts WHERE scope=? ORDER BY revision")) {
            q.setString(1, scope);
            try (var r = q.executeQuery()) {
                while (r.next()) list.add(Map.of("scope", scope, "revision", r.getInt(1), "value", r.getString(2),
                        "contentHash", r.getString(3), "createdAt", r.getLong(4),
                        "createdBy", Objects.toString(r.getString(5), "")));
            }
        } catch (SQLException e) { throw new IllegalStateException("prompt read failed", e); }
        return list;
    }

    String promptValue(String scope, int revision) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT value FROM platform_prompts WHERE scope=? AND revision=?")) {
            q.setString(1, scope); q.setInt(2, revision);
            try (var r = q.executeQuery()) { return r.next() ? r.getString(1) : null; }
        } catch (SQLException e) { throw new IllegalStateException("prompt value read failed", e); }
    }

    int appendPromptRevision(String scope, String value, String createdBy, boolean ignoreExisting) {
        int max = 0;
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT COALESCE(MAX(revision),0) FROM platform_prompts WHERE scope=?")) {
            q.setString(1, scope);
            try (var r = q.executeQuery()) { r.next(); max = r.getInt(1); }
        } catch (SQLException e) { throw new IllegalStateException("prompt max read failed", e); }
        String hash = RuntimeManifest.sha256(value == null ? "" : value);
        if (max > 0) {
            try (var c = store.connect(); var q = c.prepareStatement(
                    "SELECT value FROM platform_prompts WHERE scope=? AND revision=?")) {
                q.setString(1, scope); q.setInt(2, max);
                try (var r = q.executeQuery()) {
                    if (r.next() && Objects.equals(r.getString(1), value)) return max;
                }
            } catch (SQLException e) { throw new IllegalStateException("prompt latest read failed", e); }
        }
        int next = max + 1;
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT INTO platform_prompts(scope,revision,value,content_hash,created_at,created_by) VALUES(?,?,?,?,?,?)")) {
            q.setString(1, scope); q.setInt(2, next); q.setString(3, value == null ? "" : value);
            q.setString(4, hash); q.setLong(5, clock.getAsLong()); q.setString(6, createdBy == null ? "" : createdBy);
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("prompt save failed", e); }
        return next;
    }

    PromptCandidate promptCandidate(String scope) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT base_revision,value,created_at,updated_at FROM platform_prompt_candidates WHERE scope=?")) {
            q.setString(1, scope);
            try (var r = q.executeQuery()) {
                return r.next() ? new PromptCandidate(scope, r.getInt(1), r.getString(2), r.getLong(3), r.getLong(4)) : null;
            }
        } catch (SQLException e) { throw new IllegalStateException("prompt candidate read failed", e); }
    }

    PromptCandidate savePromptCandidate(String scope, int baseRevision, String value) {
        long now = clock.getAsLong();
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT INTO platform_prompt_candidates(scope,base_revision,value,created_at,updated_at)
                VALUES(?,?,?,?,?) ON CONFLICT(scope) DO UPDATE SET base_revision=excluded.base_revision,
                value=excluded.value, updated_at=excluded.updated_at
                """)) {
            q.setString(1, scope); q.setInt(2, baseRevision); q.setString(3, value == null ? "" : value);
            q.setLong(4, now); q.setLong(5, now); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("prompt candidate save failed", e); }
        return promptCandidate(scope);
    }

    void clearPromptCandidate(String scope) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "DELETE FROM platform_prompt_candidates WHERE scope=?")) {
            q.setString(1, scope); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("prompt candidate clear failed", e); }
    }

    // ---------- cases ----------

    List<CaseRevision> latestCases() {
        var list = new ArrayList<CaseRevision>();
        try (var c = store.connect(); var st = c.createStatement(); var r = st.executeQuery("""
                SELECT p.body,s.archived FROM platform_cases p JOIN (
                    SELECT case_id,MAX(revision) revision FROM platform_cases GROUP BY case_id
                ) m ON p.case_id=m.case_id AND p.revision=m.revision
                JOIN platform_case_state s ON s.case_id=p.case_id ORDER BY p.case_id
                """)) {
            while (r.next()) list.add(parseCase(r.getString(1), r.getInt(2)));
        } catch (SQLException e) { throw new IllegalStateException("cases read failed", e); }
        return list;
    }

    private CaseRevision parseCase(String body, int archived) {
        try {
            var node = JSON.readTree(body);
            return new CaseRevision(node.path("caseId").asText(), node.path("revision").asInt(1), node, archived == 1,
                    node.path("createdAt").asLong(0));
        } catch (IOException e) { throw new IllegalStateException("invalid case body", e); }
    }

    CaseRevision caseRevision(String caseId, int revision) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_cases WHERE case_id=? AND revision=?")) {
            q.setString(1, caseId); q.setInt(2, revision);
            try (var r = q.executeQuery()) {
                if (!r.next()) return null;
                var node = readJson(r.getString(1));
                int archived = 0;
                try (var s = c.prepareStatement("SELECT archived FROM platform_case_state WHERE case_id=?")) {
                    s.setString(1, caseId);
                    try (var ar = s.executeQuery()) { if (ar.next()) archived = ar.getInt(1); }
                }
                return new CaseRevision(caseId, revision, node, archived == 1, node.path("createdAt").asLong(0));
            }
        } catch (SQLException e) { throw new IllegalStateException("case revision read failed", e); }
    }

    List<CaseRevision> caseRevisions(String caseId) {
        var list = new ArrayList<CaseRevision>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT body FROM platform_cases WHERE case_id=? ORDER BY revision")) {
            q.setString(1, caseId);
            try (var r = q.executeQuery()) {
                while (r.next()) {
                    var node = readJson(r.getString(1));
                    list.add(new CaseRevision(caseId, node.path("revision").asInt(1), node, false,
                            node.path("createdAt").asLong(0)));
                }
            }
        } catch (SQLException e) { throw new IllegalStateException("case history read failed", e); }
        return list;
    }

    CaseRevision appendCaseRevision(CaseRevision revision, boolean archived) {
        int max = 0;
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT COALESCE(MAX(revision),0) FROM platform_cases WHERE case_id=?")) {
            q.setString(1, revision.caseId());
            try (var r = q.executeQuery()) { r.next(); max = r.getInt(1); }
        } catch (SQLException e) { throw new IllegalStateException("case max read failed", e); }
        int next = max + 1;
        ObjectNode body = revision.body().deepCopy();
        body.put("caseId", revision.caseId());
        body.put("revision", next);
        body.put("createdAt", clock.getAsLong());
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement(
                    "INSERT INTO platform_cases(case_id,revision,body,content_hash,created_at) VALUES(?,?,?,?,?)")) {
                q.setString(1, revision.caseId()); q.setInt(2, next); q.setString(3, canonical(body));
                q.setString(4, RuntimeManifest.sha256(canonical(body))); q.setLong(5, clock.getAsLong());
                q.executeUpdate();
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_case_state(case_id,latest_revision,archived,updated_at) VALUES(?,?,?,?)
                    ON CONFLICT(case_id) DO UPDATE SET latest_revision=excluded.latest_revision,
                    archived=excluded.archived, updated_at=excluded.updated_at
                    """)) {
                q.setString(1, revision.caseId()); q.setInt(2, next); q.setInt(3, archived ? 1 : 0);
                q.setLong(4, clock.getAsLong()); q.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) { throw new IllegalStateException("case save failed", e); }
        return new CaseRevision(revision.caseId(), next, body, archived, clock.getAsLong());
    }

    void setCaseArchived(String caseId, boolean archived) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "UPDATE platform_case_state SET archived=?, updated_at=? WHERE case_id=?")) {
            q.setInt(1, archived ? 1 : 0); q.setLong(2, clock.getAsLong()); q.setString(3, caseId);
            if (q.executeUpdate() != 1) throw new NoSuchElementException(caseId);
        } catch (SQLException e) { throw new IllegalStateException("case archive failed", e); }
    }

    void recordSuite(String suiteHash, String parentHash) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "INSERT OR IGNORE INTO platform_suites(suite_hash,created_at,parent_hash) VALUES(?,?,?)")) {
            q.setString(1, suiteHash); q.setLong(2, clock.getAsLong()); q.setString(3, parentHash);
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("suite record failed", e); }
    }

    List<Map<String,Object>> suitesReferencing(String caseId) {
        var result = new ArrayList<Map<String,Object>>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT suite_hash,body FROM studio_suites ORDER BY suite_hash")) {
            while (r.next()) {
                var body = readJson(r.getString(2));
                for (var row : body.path("cases")) {
                    if (caseId.equals(row.path("caseId").asText())) {
                        result.add(Map.of("suiteHash", r.getString(1), "caseId", caseId));
                        break;
                    }
                }
            }
        } catch (SQLException e) { throw new IllegalStateException("suite references read failed", e); }
        return result;
    }

    // ---------- candidates ----------

    void saveCandidate(Candidate candidate) {
        long now = clock.getAsLong();
        try (var c = store.connect()) {
            var existing = candidate(candidate.candidateHash());
            if (existing == null) {
                try (var q = c.prepareStatement("""
                        INSERT INTO platform_candidates(candidate_hash,base_release_seq,base_hash,manifest_json,
                        changes_json,dependency_json,status,blockers_json,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?)
                        """)) {
                    q.setString(1, candidate.candidateHash()); q.setLong(2, candidate.baseReleaseSeq());
                    q.setString(3, candidate.baseHash()); q.setString(4, canonical(candidate.manifest()));
                    q.setString(5, canonical(candidate.changes())); q.setString(6, canonical(candidate.dependency()));
                    q.setString(7, candidate.status()); q.setString(8, canonical(candidate.blockers()));
                    q.setLong(9, now); q.setLong(10, now); q.executeUpdate();
                }
            } else {
                try (var q = c.prepareStatement(
                        "UPDATE platform_candidates SET status=?,blockers_json=?,updated_at=? WHERE candidate_hash=?")) {
                    q.setString(1, candidate.status()); q.setString(2, canonical(candidate.blockers()));
                    q.setLong(3, now); q.setString(4, candidate.candidateHash()); q.executeUpdate();
                }
            }
        } catch (SQLException e) { throw new IllegalStateException("candidate save failed", e); }
    }

    Candidate candidate(String hash) {
        if (hash == null) return null;
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT * FROM platform_candidates WHERE candidate_hash=?")) {
            q.setString(1, hash);
            try (var r = q.executeQuery()) { return r.next() ? mapCandidate(r) : null; }
        } catch (SQLException e) { throw new IllegalStateException("candidate read failed", e); }
    }

    private Candidate mapCandidate(ResultSet r) throws SQLException {
        try {
            return new Candidate(r.getString("candidate_hash"), r.getLong("base_release_seq"),
                    r.getString("base_hash"), JSON.readValue(r.getString("manifest_json"), RuntimeManifest.class),
                    readJson(r.getString("changes_json")), readJson(r.getString("dependency_json")),
                    r.getString("status"), JSON.readValue(r.getString("blockers_json"),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                    r.getLong("created_at"), r.getLong("updated_at"));
        } catch (IOException e) { throw new IllegalStateException("invalid candidate row", e); }
    }

    List<Candidate> candidates() {
        var list = new ArrayList<Candidate>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT * FROM platform_candidates ORDER BY created_at DESC")) {
            while (r.next()) list.add(mapCandidate(r));
        } catch (SQLException e) { throw new IllegalStateException("candidates read failed", e); }
        return list;
    }

    // ---------- tasks / evidence ----------

    void saveTask(TaskView task) {
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_tasks(task_id,parent_task_id,purpose,candidate_hash,baseline_hash,
                    suite_hash,plan_json,status,diagnostic,created_at,updated_at,cancelled)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(task_id) DO UPDATE SET status=excluded.status, updated_at=excluded.updated_at,
                    cancelled=excluded.cancelled, plan_json=excluded.plan_json
                    """)) {
                q.setString(1, task.taskId()); q.setString(2, task.parentTaskId()); q.setString(3, task.purpose());
                q.setString(4, task.candidateHash()); q.setString(5, task.baselineHash()); q.setString(6, task.suiteHash());
                q.setString(7, canonical(task.plan())); q.setString(8, task.status());
                q.setInt(9, task.diagnostic() ? 1 : 0); q.setLong(10, task.createdAt()); q.setLong(11, task.updatedAt());
                q.setInt(12, task.cancelled() ? 1 : 0); q.executeUpdate();
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_task_items(task_id,item_id,case_id,arm,mode,trial,status,report_seq,
                    error,evidence_hash,attempts) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(task_id,item_id) DO UPDATE SET status=excluded.status, report_seq=excluded.report_seq,
                    error=excluded.error, evidence_hash=excluded.evidence_hash, attempts=excluded.attempts
                    """)) {
                for (var item : task.items()) {
                    q.setString(1, task.taskId()); q.setInt(2, item.itemId()); q.setString(3, item.caseId());
                    q.setString(4, item.arm()); q.setString(5, item.mode()); q.setInt(6, item.trial());
                    q.setString(7, item.status());
                    if (item.reportSeq() == null) q.setNull(8, Types.INTEGER); else q.setLong(8, item.reportSeq());
                    q.setString(9, item.error()); q.setString(10, item.evidenceHash()); q.setInt(11, item.attempts());
                    q.addBatch();
                }
                q.executeBatch();
            }
            c.commit();
        } catch (SQLException e) { throw new IllegalStateException("task save failed", e); }
    }

    TaskView task(String taskId) {
        try (var c = store.connect(); var q = c.prepareStatement("SELECT * FROM platform_tasks WHERE task_id=?")) {
            q.setString(1, taskId);
            try (var r = q.executeQuery()) {
                if (!r.next()) return null;
                var items = new ArrayList<TaskItemView>();
                try (var iq = c.prepareStatement("SELECT * FROM platform_task_items WHERE task_id=? ORDER BY item_id")) {
                    iq.setString(1, taskId);
                    try (var ir = iq.executeQuery()) {
                        while (ir.next()) {
                            items.add(new TaskItemView(ir.getInt("item_id"), ir.getString("case_id"),
                                    ir.getString("arm"), ir.getString("mode"), ir.getInt("trial"),
                                    ir.getString("status"), nullableLong(ir,"report_seq"),
                                    ir.getString("error"), ir.getString("evidence_hash"), ir.getInt("attempts")));
                        }
                    }
                }
                return new TaskView(r.getString("task_id"), r.getString("parent_task_id"),
                        r.getString("purpose"), r.getString("candidate_hash"), r.getString("baseline_hash"),
                        r.getString("suite_hash"), readJson(r.getString("plan_json")), r.getString("status"),
                        r.getInt("diagnostic") == 1, r.getLong("created_at"), r.getLong("updated_at"),
                        r.getInt("cancelled") == 1, items);
            }
        } catch (SQLException e) { throw new IllegalStateException("task read failed", e); }
    }

    List<TaskView> tasks() {
        // Release the index cursor before loading details on another connection.
        // A pending writer blocks nested readers while waiting for the index reader.
        var ids = new ArrayList<String>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT task_id FROM platform_tasks ORDER BY created_at DESC LIMIT 100")) {
            while (r.next()) ids.add(r.getString(1));
        } catch (SQLException e) { throw new IllegalStateException("tasks read failed", e); }
        var list = new ArrayList<TaskView>();
        for (var id : ids) {
            var row = task(id);
            if (row != null) list.add(row);
        }
        return list;
    }

    boolean claimTaskItem(String taskId, int itemId) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                UPDATE platform_task_items SET status='running', attempts=attempts+1
                WHERE task_id=? AND item_id=? AND status IN ('queued','planned')
                  AND EXISTS (SELECT 1 FROM platform_tasks WHERE task_id=? AND cancelled=0)
                """)) {
            q.setString(1, taskId);
            q.setInt(2, itemId);
            q.setString(3, taskId);
            return q.executeUpdate() == 1;
        } catch (SQLException e) { throw new IllegalStateException("claim task item", e); }
    }

    void updateTaskItem(String taskId, int itemId, String status, Long reportSeq, String error,
                        String evidenceHash, int attempts) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                UPDATE platform_task_items SET status=?, report_seq=?, error=?, evidence_hash=?, attempts=?
                WHERE task_id=? AND item_id=? AND status <> 'cancelled'
                """)) {
            q.setString(1, status);
            if (reportSeq == null) q.setNull(2, Types.INTEGER); else q.setLong(2, reportSeq);
            q.setString(3, error); q.setString(4, evidenceHash); q.setInt(5, attempts);
            q.setString(6, taskId); q.setInt(7, itemId);
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("task item update failed", e); }
    }

    void saveEvidence(EvidenceView evidence) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT OR REPLACE INTO platform_evidence(task_id,case_id,arm,mode,trial,report_seq,
                candidate_hash,baseline_hash,suite_hash,dependency_hash,status,body_hash,complete,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            q.setString(1, evidence.taskId()); q.setString(2, evidence.caseId()); q.setString(3, evidence.arm());
            q.setString(4, evidence.mode()); q.setInt(5, evidence.trial()); q.setLong(6, evidence.reportSeq());
            q.setString(7, evidence.candidateHash()); q.setString(8, evidence.baselineHash());
            q.setString(9, evidence.suiteHash()); q.setString(10, evidence.dependencyHash());
            q.setString(11, evidence.status()); q.setString(12, evidence.bodyHash());
            q.setInt(13, evidence.complete() ? 1 : 0); q.setLong(14, evidence.createdAt());
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("evidence save failed", e); }
    }

    List<EvidenceView> evidenceForCandidate(String candidateHash) {
        var list = new ArrayList<EvidenceView>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT * FROM platform_evidence WHERE candidate_hash=? ORDER BY created_at,task_id,case_id,arm,mode,trial")) {
            q.setString(1, candidateHash);
            try (var r = q.executeQuery()) { while (r.next()) list.add(mapEvidence(r)); }
        } catch (SQLException e) { throw new IllegalStateException("evidence read failed", e); }
        return list;
    }

    List<EvidenceView> evidenceForTask(String taskId) {
        var list = new ArrayList<EvidenceView>();
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT * FROM platform_evidence WHERE task_id=? ORDER BY case_id,arm,mode,trial")) {
            q.setString(1, taskId);
            try (var r = q.executeQuery()) { while (r.next()) list.add(mapEvidence(r)); }
        } catch (SQLException e) { throw new IllegalStateException("evidence read failed", e); }
        return list;
    }

    private EvidenceView mapEvidence(ResultSet r) throws SQLException {
        return new EvidenceView(r.getString("task_id"), r.getString("case_id"), r.getString("arm"),
                r.getString("mode"), r.getInt("trial"), r.getLong("report_seq"),
                r.getString("candidate_hash"), r.getString("baseline_hash"), r.getString("suite_hash"),
                r.getString("dependency_hash"), r.getString("status"), r.getString("body_hash"),
                r.getInt("complete") == 1, r.getLong("created_at"));
    }

    void saveRunMeta(long runSeq, String taskId, String batchId, String caseId, String arm, String mode,
                     int trial, String candidateHash, String baselineHash, String suiteHash,
                     String dependencyHash, boolean complete, String bodyHash, String parentTaskId) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT OR REPLACE INTO platform_run_meta(run_seq,task_id,batch_id,case_id,arm,mode,trial,
                candidate_hash,baseline_hash,suite_hash,dependency_hash,complete,body_hash,parent_task_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            q.setLong(1, runSeq); q.setString(2, taskId); q.setString(3, batchId); q.setString(4, caseId);
            q.setString(5, arm); q.setString(6, mode); q.setInt(7, trial); q.setString(8, candidateHash);
            q.setString(9, baselineHash); q.setString(10, suiteHash); q.setString(11, dependencyHash);
            q.setInt(12, complete ? 1 : 0); q.setString(13, bodyHash); q.setString(14, parentTaskId);
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("run meta save failed", e); }
    }

    void updateTaskStatus(String taskId, String status, boolean cancelled) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "UPDATE platform_tasks SET status=?, cancelled=?, updated_at=? WHERE task_id=? AND cancelled=0")) {
            q.setString(1, status); q.setInt(2, cancelled ? 1 : 0); q.setLong(3, clock.getAsLong());
            q.setString(4, taskId); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("task status update failed", e); }
    }

    void setTaskDiagnostic(String taskId, boolean diagnostic) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "UPDATE platform_tasks SET diagnostic=?, updated_at=? WHERE task_id=?")) {
            q.setInt(1, diagnostic ? 1 : 0); q.setLong(2, clock.getAsLong()); q.setString(3, taskId);
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("task diagnostic update failed", e); }
    }

    void saveChatValidation(String candidateHash, String dependencyHash, String evidenceHash, Object summary) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT INTO platform_chat_validations(candidate_hash,dependency_hash,evidence_hash,created_at,summary)
                VALUES(?,?,?,?,?) ON CONFLICT(candidate_hash) DO UPDATE SET
                dependency_hash=excluded.dependency_hash, evidence_hash=excluded.evidence_hash,
                created_at=excluded.created_at, summary=excluded.summary
                """)) {
            q.setString(1, candidateHash); q.setString(2, dependencyHash); q.setString(3, evidenceHash);
            q.setLong(4, clock.getAsLong()); q.setString(5, canonical(summary)); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("chat validation save failed", e); }
    }

    Map<String,Object> chatValidation(String candidateHash) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT dependency_hash,evidence_hash,created_at,summary FROM platform_chat_validations WHERE candidate_hash=?")) {
            q.setString(1, candidateHash);
            try (var r = q.executeQuery()) {
                if (!r.next()) return null;
                return Map.of("dependencyHash", r.getString(1), "evidenceHash", r.getString(2),
                        "createdAt", r.getLong(3), "summary", readJson(r.getString(4)));
            }
        } catch (SQLException e) { throw new IllegalStateException("chat validation read failed", e); }
    }

    // ---------- releases ----------

    ReleaseView createRelease(String releaseId, Long parentSeq, String baseHash, String candidateHash,
                              String contentHash, String manifestJson, String status, Long rollbackTargetSeq,
                              String reason, String actor, String sessionId, String idempotencyKey,
                              String sourceCandidateHash, List<String> targets) {
        long now = clock.getAsLong();
        long seq;
        try (var c = store.connect()) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_releases(release_id,parent_seq,base_hash,candidate_hash,content_hash,
                    manifest_json,status,rollback_target_seq,reason,actor,session_id,idempotency_key,
                    created_at,updated_at,source_candidate_hash)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING seq
                    """)) {
                q.setString(1, releaseId);
                if (parentSeq == null) q.setNull(2, Types.INTEGER); else q.setLong(2, parentSeq);
                q.setString(3, baseHash); q.setString(4, candidateHash); q.setString(5, contentHash);
                q.setString(6, manifestJson); q.setString(7, status);
                if (rollbackTargetSeq == null) q.setNull(8, Types.INTEGER); else q.setLong(8, rollbackTargetSeq);
                q.setString(9, StudioEvidence.mask(reason)); q.setString(10, StudioEvidence.mask(actor));
                q.setString(11, sessionId == null ? "" : sessionId); q.setString(12, idempotencyKey);
                q.setLong(13, now); q.setLong(14, now); q.setString(15, sourceCandidateHash);
                try (var r = q.executeQuery()) { r.next(); seq = r.getLong(1); }
            }
            try (var q = c.prepareStatement("""
                    INSERT INTO platform_release_targets(release_seq,instance_id,desired_hash,desired_seq,
                    desired_release_id) VALUES(?,?,?,?,?)
                    """)) {
                for (var target : targets) {
                    q.setLong(1, seq); q.setString(2, target); q.setString(3, contentHash);
                    q.setLong(4, seq); q.setString(5, releaseId); q.addBatch();
                }
                q.executeBatch();
            }
            c.commit();
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) throw new IllegalStateException("idempotent_duplicate", e);
            throw new IllegalStateException("release create failed", e);
        }
        return release(seq);
    }

    ReleaseView release(long seq) {
        try (var c = store.connect(); var q = c.prepareStatement("SELECT * FROM platform_releases WHERE seq=?")) {
            q.setLong(1, seq);
            try (var r = q.executeQuery()) { return r.next() ? mapRelease(c, r) : null; }
        } catch (SQLException e) { throw new IllegalStateException("release read failed", e); }
    }

    ReleaseView releaseByIdempotency(String key) {
        if (key == null || key.isBlank()) return null;
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT seq FROM platform_releases WHERE idempotency_key=?")) {
            q.setString(1, key);
            try (var r = q.executeQuery()) { return r.next() ? release(r.getLong(1)) : null; }
        } catch (SQLException e) { throw new IllegalStateException("release idempotency read failed", e); }
    }

    List<ReleaseView> releases() {
        // Release the index cursor before loading details on another connection.
        // A pending writer blocks nested readers while waiting for the index reader.
        var ids = new ArrayList<Long>();
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT seq FROM platform_releases ORDER BY seq DESC LIMIT 100")) {
            while (r.next()) ids.add(r.getLong(1));
        } catch (SQLException e) { throw new IllegalStateException("releases read failed", e); }
        var list = new ArrayList<ReleaseView>();
        for (var id : ids) {
            var row = release(id);
            if (row != null) list.add(row);
        }
        return list;
    }

    long latestReleaseSeq() {
        try (var c = store.connect(); var st = c.createStatement();
             var r = st.executeQuery("SELECT COALESCE(MAX(seq),0) FROM platform_releases")) {
            r.next(); return r.getLong(1);
        } catch (SQLException e) { throw new IllegalStateException("release seq read failed", e); }
    }

    ReleaseView mapRelease(Connection c, ResultSet r) throws SQLException {
        long seq = r.getLong("seq");
        var targets = new ArrayList<TargetView>();
        try (var q = c.prepareStatement(
                "SELECT * FROM platform_release_targets WHERE release_seq=? ORDER BY instance_id")) {
            q.setLong(1, seq);
            try (var tr = q.executeQuery()) {
                while (tr.next()) {
                    targets.add(new TargetView(tr.getString("instance_id"), tr.getString("desired_hash"),
                            tr.getLong("desired_seq"), tr.getString("desired_release_id"), tr.getString("state"),
                            tr.getString("observed_hash"), tr.getLong("observed_seq"), tr.getString("build_sha"),
                            tr.getString("reason"), tr.getLong("last_observed_at"), tr.getLong("ack_seq"),
                            tr.getString("ack_hash")));
                }
            }
        }
        var events = new ArrayList<EventView>();
        try (var q = c.prepareStatement(
                "SELECT * FROM platform_release_events WHERE release_seq=? ORDER BY seq")) {
            q.setLong(1, seq);
            try (var er = q.executeQuery()) {
                while (er.next()) events.add(new EventView(er.getLong("seq"), nullableLong(er,"release_seq"),
                        er.getString("type"), er.getString("actor"), er.getString("session_id"),
                        er.getString("reason"), readJson(er.getString("data_json")), er.getLong("created_at")));
            }
        }
        return new ReleaseView(seq, r.getString("release_id"), nullableLong(r,"parent_seq"),
                r.getString("base_hash"), r.getString("candidate_hash"), r.getString("content_hash"),
                r.getString("manifest_json"), r.getString("status"), nullableLong(r,"rollback_target_seq"),
                r.getString("reason"), r.getString("actor"), r.getString("session_id"),
                r.getString("idempotency_key"), r.getLong("created_at"), nullableLong(r,"confirmed_at"),
                nullableLong(r,"activated_at"), List.copyOf(targets), List.copyOf(events));
    }

    void updateReleaseStatus(long seq, String status, Long activatedAt) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "UPDATE platform_releases SET status=?, activated_at=COALESCE(?,activated_at), updated_at=? WHERE seq=?")) {
            q.setString(1, status);
            if (activatedAt == null) q.setNull(2, Types.INTEGER); else q.setLong(2, activatedAt);
            q.setLong(3, clock.getAsLong()); q.setLong(4, seq); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("release status update failed", e); }
    }

    void setReleaseConfirmed(long seq, long confirmedAt) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "UPDATE platform_releases SET status='confirmed', confirmed_at=?, updated_at=? WHERE seq=?")) {
            q.setLong(1, confirmedAt); q.setLong(2, clock.getAsLong()); q.setLong(3, seq); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("release confirm update failed", e); }
    }

    void saveTarget(long releaseSeq, TargetView target) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT INTO platform_release_targets(release_seq,instance_id,desired_hash,desired_seq,
                desired_release_id,state,observed_hash,observed_seq,build_sha,reason,last_observed_at,ack_seq,ack_hash)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(release_seq,instance_id) DO UPDATE SET state=excluded.state,
                observed_hash=excluded.observed_hash, observed_seq=excluded.observed_seq,
                build_sha=excluded.build_sha, reason=excluded.reason,
                last_observed_at=excluded.last_observed_at, ack_seq=excluded.ack_seq, ack_hash=excluded.ack_hash
                """)) {
            q.setLong(1, releaseSeq); q.setString(2, target.instanceId()); q.setString(3, target.desiredHash());
            q.setLong(4, target.desiredSeq()); q.setString(5, target.desiredReleaseId()); q.setString(6, target.state());
            q.setString(7, target.observedHash()); q.setLong(8, target.observedSeq()); q.setString(9, target.buildSha());
            q.setString(10, target.reason()); q.setLong(11, target.lastObservedAt()); q.setLong(12, target.ackSeq());
            q.setString(13, target.ackHash()); q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("target save failed", e); }
    }

    void addReleaseEvent(Long releaseSeq, String type, String actor, String sessionId, String reason, Object data) {
        try (var c = store.connect(); var q = c.prepareStatement("""
                INSERT INTO platform_release_events(release_seq,type,actor,session_id,reason,data_json,created_at)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            if (releaseSeq == null) q.setNull(1, Types.INTEGER); else q.setLong(1, releaseSeq);
            q.setString(2, type); q.setString(3, StudioEvidence.mask(actor));
            q.setString(4, sessionId == null ? "" : sessionId); q.setString(5, StudioEvidence.mask(reason));
            q.setString(6, StudioEvidence.copy(data == null ? Map.of() : data).toString()); q.setLong(7, clock.getAsLong());
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("release event save failed", e); }
    }

    // ---------- settings helpers ----------

    String setting(String key, String fallback) { return store.getSetting(key).orElse(fallback); }
    void setSetting(String key, String value) { store.setSetting(key, value); }
}
