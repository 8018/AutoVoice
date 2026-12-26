package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Release, target-receipt, and release-event persistence helper for {@link SkillPlatformStore}.
 */
final class SkillPlatformReleaseStore {
    private final SqliteSkillStore store;
    private final LongSupplier clock;
    private final Function<String, JsonNode> jsonReader;

    SkillPlatformReleaseStore(SqliteSkillStore store, LongSupplier clock, Function<String, JsonNode> jsonReader) {
        this.store = store;
        this.clock = clock;
        this.jsonReader = jsonReader;
    }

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
            if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                throw new IllegalStateException("idempotent_duplicate", e);
            }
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
                while (er.next()) {
                    events.add(new EventView(er.getLong("seq"), nullableLong(er, "release_seq"),
                            er.getString("type"), er.getString("actor"), er.getString("session_id"),
                            er.getString("reason"), jsonReader.apply(er.getString("data_json")),
                            er.getLong("created_at")));
                }
            }
        }
        return new ReleaseView(seq, r.getString("release_id"), nullableLong(r, "parent_seq"),
                r.getString("base_hash"), r.getString("candidate_hash"), r.getString("content_hash"),
                r.getString("manifest_json"), r.getString("status"), nullableLong(r, "rollback_target_seq"),
                r.getString("reason"), r.getString("actor"), r.getString("session_id"),
                r.getString("idempotency_key"), r.getLong("created_at"), nullableLong(r, "confirmed_at"),
                nullableLong(r, "activated_at"), List.copyOf(targets), List.copyOf(events));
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
            q.setString(6, StudioEvidence.copy(data == null ? Map.of() : data).toString());
            q.setLong(7, clock.getAsLong());
            q.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("release event save failed", e); }
    }

    private static Long nullableLong(ResultSet r, String col) throws SQLException {
        long value = r.getLong(col);
        return r.wasNull() ? null : value;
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

    Map<String, Object> chatValidation(String candidateHash) {
        try (var c = store.connect(); var q = c.prepareStatement(
                "SELECT dependency_hash,evidence_hash,created_at,summary FROM platform_chat_validations WHERE candidate_hash=?")) {
            q.setString(1, candidateHash);
            try (var r = q.executeQuery()) {
                if (!r.next()) return null;
                return Map.of("dependencyHash", r.getString(1), "evidenceHash", r.getString(2),
                        "createdAt", r.getLong(3), "summary", jsonReader.apply(r.getString(4)));
            }
        } catch (SQLException e) { throw new IllegalStateException("chat validation read failed", e); }
    }
}
