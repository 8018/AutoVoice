package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** SQLite storage for case revisions, evaluation runs, task execution and evidence. */
final class SkillPlatformEvaluationStore {
    private final SqliteSkillStore store;
    private final LongSupplier clock;
    private final Function<String, JsonNode> jsonReader;

    SkillPlatformEvaluationStore(SqliteSkillStore store, LongSupplier clock, Function<String, JsonNode> jsonReader) {
        this.store = store;
        this.clock = clock;
        this.jsonReader = jsonReader;
    }

    private static Long nullableLong(ResultSet r, String column) throws SQLException {
        Object value = r.getObject(column);
        return value == null ? null : ((Number) value).longValue();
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
                var node = jsonReader.apply(r.getString(1));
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
                    var node = jsonReader.apply(r.getString(1));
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
                var body = jsonReader.apply(r.getString(2));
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
                        r.getString("suite_hash"), jsonReader.apply(r.getString("plan_json")), r.getString("status"),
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
}
