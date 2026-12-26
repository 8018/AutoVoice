package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.sql.*;
import java.util.*;

/** SQLite persistence for unified platform V1 objects. All writes are append-only revisions. */
final class SkillPlatformStore {
    private final SqliteSkillStore store;
    private final SkillPlatformEvaluationStore evaluation;
    private final java.util.function.LongSupplier clock;

    SkillPlatformStore(SqliteSkillStore store) { this(store, System::currentTimeMillis); }
    SkillPlatformStore(SqliteSkillStore store, java.util.function.LongSupplier clock) {
        this.store = store;
        this.clock = clock;
        this.evaluation = new SkillPlatformEvaluationStore(store, clock, SkillPlatformStore::readJson);
    }

    SqliteSkillStore legacy() { return store; }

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
        store.requireTransaction();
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
            try (var q = c.prepareStatement("INSERT INTO platform_connection_revisions(id,revision,body,created_at) VALUES(?,?,?,?)")) {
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
        } catch (SQLException e) { throw new IllegalStateException("connection save failed", e); }
        return next;
    }

    /** Persisted tombstones survive credential rotation, restarts and rollback. */
    Map<String, Long> revocationWatermarks() {
        try (var c = store.connect()) { return revocationWatermarks(c); }
        catch (SQLException e) { throw new IllegalStateException("credential history unavailable", e); }
    }

    static Map<String, Long> revocationWatermarks(Connection c) {
        var result = new TreeMap<String, Long>();
        try (var st = c.createStatement();
             var rows = st.executeQuery("""
                     SELECT id, MAX(revision) FROM platform_connection_revisions
                     WHERE json_extract(body, '$.revoked') = 1 GROUP BY id
                     """)) {
            while (rows.next()) result.put(rows.getString(1), rows.getLong(2));
        } catch (SQLException e) { throw new IllegalStateException("credential history unavailable", e); }
        return Map.copyOf(result);
    }

    boolean previouslyRevoked(String id, String authValue) {
        long cutoff = revocationWatermarks().getOrDefault(id, -1L);
        if (cutoff < 0 || authValue.isBlank()) return false;
        try (var c = store.connect(); var q = c.prepareStatement("""
                SELECT 1 FROM platform_connection_revisions
                WHERE id=? AND revision<=? AND json_extract(body, '$.authValue')=? LIMIT 1
                """)) {
            q.setString(1, id);
            q.setLong(2, cutoff);
            q.setString(3, authValue);
            try (var rows = q.executeQuery()) { return rows.next(); }
        } catch (SQLException e) { throw new IllegalStateException("credential history unavailable", e); }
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

    List<CaseRevision> latestCases() {
        return evaluation.latestCases();
    }

    CaseRevision caseRevision(String caseId, int revision) {
        return evaluation.caseRevision(caseId, revision);
    }

    List<CaseRevision> caseRevisions(String caseId) {
        return evaluation.caseRevisions(caseId);
    }

    CaseRevision appendCaseRevision(CaseRevision revision, boolean archived) {
        return evaluation.appendCaseRevision(revision, archived);
    }

    void setCaseArchived(String caseId, boolean archived) {
        evaluation.setCaseArchived(caseId, archived);
    }

    void recordSuite(String suiteHash, String parentHash) {
        evaluation.recordSuite(suiteHash, parentHash);
    }

    List<Map<String,Object>> suitesReferencing(String caseId) {
        return evaluation.suitesReferencing(caseId);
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

    void saveTask(TaskView task) {
        evaluation.saveTask(task);
    }

    TaskView task(String taskId) {
        return evaluation.task(taskId);
    }

    List<TaskView> tasks() {
        return evaluation.tasks();
    }

    boolean claimTaskItem(String taskId, int itemId) {
        return evaluation.claimTaskItem(taskId, itemId);
    }

    void updateTaskItem(String taskId, int itemId, String status, Long reportSeq, String error,
                        String evidenceHash, int attempts) {
        evaluation.updateTaskItem(taskId, itemId, status, reportSeq, error, evidenceHash, attempts);
    }

    void saveEvidence(EvidenceView evidence) {
        evaluation.saveEvidence(evidence);
    }

    List<EvidenceView> evidenceForCandidate(String candidateHash) {
        return evaluation.evidenceForCandidate(candidateHash);
    }

    List<EvidenceView> evidenceForTask(String taskId) {
        return evaluation.evidenceForTask(taskId);
    }

    void saveRunMeta(long runSeq, String taskId, String batchId, String caseId, String arm, String mode,
                     int trial, String candidateHash, String baselineHash, String suiteHash,
                     String dependencyHash, boolean complete, String bodyHash, String parentTaskId) {
        evaluation.saveRunMeta(runSeq, taskId, batchId, caseId, arm, mode, trial, candidateHash,
                baselineHash, suiteHash, dependencyHash, complete, bodyHash, parentTaskId);
    }

    void updateTaskStatus(String taskId, String status, boolean cancelled) { evaluation.updateTaskStatus(taskId, status, cancelled); }
    void setTaskDiagnostic(String taskId, boolean diagnostic) { evaluation.setTaskDiagnostic(taskId, diagnostic); }
    void saveChatValidation(String candidateHash, String dependencyHash, String evidenceHash, Object summary) {
        releaseStore().saveChatValidation(candidateHash, dependencyHash, evidenceHash, summary);
    }
    Map<String, Object> chatValidation(String candidateHash) { return releaseStore().chatValidation(candidateHash); }

    private SkillPlatformReleaseStore releaseStore() {
        return new SkillPlatformReleaseStore(store, clock, SkillPlatformStore::readJson);
    }

    ReleaseView createRelease(String releaseId, Long parentSeq, String baseHash, String candidateHash,
                              String contentHash, String manifestJson, String status, Long rollbackTargetSeq,
                              String reason, String actor, String sessionId, String idempotencyKey,
                              String sourceCandidateHash, List<String> targets) {
        return releaseStore().createRelease(releaseId, parentSeq, baseHash, candidateHash, contentHash,
                manifestJson, status, rollbackTargetSeq, reason, actor, sessionId, idempotencyKey,
                sourceCandidateHash, targets);
    }

    ReleaseView release(long seq) { return releaseStore().release(seq); }
    ReleaseView releaseByIdempotency(String key) { return releaseStore().releaseByIdempotency(key); }
    List<ReleaseView> releases() { return releaseStore().releases(); }
    long releaseWatermark() { return releaseStore().watermark(); }
    long latestReleaseSeq() { return releaseStore().latestReleaseSeq(); }
    ReleaseView mapRelease(Connection c, ResultSet r) throws SQLException { return releaseStore().mapRelease(c, r); }
    void updateReleaseStatus(long seq, String status, Long activatedAt) { releaseStore().updateReleaseStatus(seq, status, activatedAt); }
    void setReleaseConfirmed(long seq, long confirmedAt) { releaseStore().setReleaseConfirmed(seq, confirmedAt); }
    void saveTarget(long releaseSeq, TargetView target) { releaseStore().saveTarget(releaseSeq, target); }
    void addReleaseEvent(Long releaseSeq, String type, String actor, String sessionId, String reason, Object data) {
        releaseStore().addReleaseEvent(releaseSeq, type, actor, sessionId, reason, data);
    }

    // ---------- settings helpers ----------

    String setting(String key, String fallback) { return store.getSetting(key).orElse(fallback); }
    void setSetting(String key, String value) { store.setSetting(key, value); }
}
