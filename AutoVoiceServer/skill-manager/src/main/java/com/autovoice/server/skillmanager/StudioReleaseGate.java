package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.sql.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.autovoice.server.skillmanager.StudioRelease.missing;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** Enforce the minimum regression set in docs/qa/skill-business-cases.md for each release. */
final class StudioReleaseGate {
    private record Attempt(String id,String variant,String mode,int trial) {}
    // This independent resource is shipped with the manager. Suite uploaders can add
    // stronger assertions, but cannot redefine a required case by reusing its ID.
    private static final Map<String,com.fasterxml.jackson.databind.JsonNode> CRITICAL=loadMinimum();

    private static Map<String,com.fasterxml.jackson.databind.JsonNode> loadMinimum() {
        try (var in=StudioReleaseGate.class.getResourceAsStream("/studio-regression.json")) {
            var rows=JSON.readTree(Objects.requireNonNull(in));
            var minimum=new HashMap<String,com.fasterxml.jackson.databind.JsonNode>();
            rows.fields().forEachRemaining(e->minimum.put(e.getKey(),e.getValue()));
            if (minimum.isEmpty()) throw new IllegalStateException("Missing critical regressions");
            return Map.copyOf(minimum);
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static boolean includes(com.fasterxml.jackson.databind.JsonNode actual,
                                    com.fasterxml.jackson.databind.JsonNode minimum) {
        if (minimum.isObject()) {
            for (var it=minimum.fields();it.hasNext();) {
                var field=it.next();
                if (!includes(actual.path(field.getKey()),field.getValue())) return false;
            }
            return actual.isObject();
        }
        if (minimum.isArray()) {
            var values=new HashSet<com.fasterxml.jackson.databind.JsonNode>();
            actual.forEach(values::add);
            for (var value:minimum) if (!values.contains(value)) return false;
            return actual.isArray();
        }
        return minimum.equals(actual);
    }

    private static boolean coverage(EvaluationSuiteStore.Case row) {
        var min=CRITICAL.get(row.caseId());
        return min==null || (row.input().equals(min.path("input").asText())
                && includes(row.assertions(),min.path("assertions")));
    }

    private static boolean accepted(boolean mustPass,String status,String body,boolean protocolRequired) {
        try {
            var report=JSON.readTree(body);
            if (report==null || !status.equals(report.path("status").asText())) return false;
            var scope=report.at("/events/0/data");
            // This gate authorizes a skill revision only. A worker report cannot prove a physical launch.
            if (!"未采集".equals(scope.path("device").asText()) || !"已采集".equals(scope.path("model").asText())
                    || !(protocolRequired ? "已核验" : "未采集").equals(scope.path("protocol").asText())) return false;
            if ("通过".equals(status)) return true;
            return !mustPass && "失败".equals(status) && scope.path("onlyMissingPositive").asBoolean(false);
        } catch (java.io.IOException invalid) { return false; }
    }

    static Set<Long> check(Connection c,String snapshot,String candidate,long rollback,String suite,String baselineHash,
                           String candidateHash,Draft draft,List<EvaluationSuiteStore.Case> cases) throws SQLException {
        if (!cases.stream().map(EvaluationSuiteStore.Case::caseId).toList().containsAll(CRITICAL.keySet())
                || !cases.stream().allMatch(StudioReleaseGate::coverage)) throw missing();
        Set<Long> reports=new HashSet<>();
        if (draft!=null) {
            if (cases.stream().noneMatch(row->!CRITICAL.containsKey(row.caseId()) && row.group().equals("target")
                    && row.assertions().has("replyContains") && draft.examples().stream().anyMatch(e->e.input().equals(row.input()))))
                throw missing();
            try(var q=c.prepareStatement("""
                    SELECT seq,status,body FROM studio_runs WHERE snapshot=? AND candidate=? AND owner=? AND idx=?
                    AND mode='single' ORDER BY seq DESC LIMIT 1
                    """)) {
                q.setString(1,snapshot);q.setString(2,candidate);q.setString(3,candidate);
                for(int i=0;i<draft.examples().size();i++) {
                    q.setInt(4,i);
                    try(var r=q.executeQuery()) {
                        if(!r.next() || !"通过".equals(r.getString(2)) || r.getString(3)==null) throw missing();
                        try {
                            var body=JSON.readTree(r.getString(3));
                            if(!"通过".equals(body.path("status").asText()) || !body.path("events").isArray()
                                    || !body.path("reasons").isArray() || !body.path("reasons").isEmpty()) throw missing();
                        } catch(java.io.IOException invalid) { throw missing(); }
                        reports.add(r.getLong(1));
                    }
                }
            }
        }
        var required=new HashMap<Attempt,Boolean>();
        var protocolCases=new HashSet<String>();
        for(var row:cases) if(StudioNavigationEvidence.requested(row)) protocolCases.add(row.caseId());
        for(var row:cases) for(String variant:List.of("baseline","candidate")) {
            // The old rule may legitimately lack a new positive. On reversal only that change may disappear.
            boolean oldPositive= !CRITICAL.containsKey(row.caseId()) && row.group().equals("target")
                    && (variant.equals("baseline") == (rollback==0));
            required.put(new Attempt(row.caseId(),variant,"replay",0),!oldPositive);
            for(int trial=0;trial<3;trial++)required.put(new Attempt(row.caseId(),variant,"model",trial),!oldPositive);
        }
        try(var q=c.prepareStatement("""
                SELECT r.seq,r.mode,r.status,r.body,e.* FROM studio_runs r JOIN studio_evaluations e ON r.seq=e.run_seq
                WHERE r.snapshot=? AND r.candidate=? AND e.rollback_id=? AND e.suite_hash=? ORDER BY r.seq DESC
                """)) {
            q.setString(1,snapshot);q.setString(2,candidate);q.setLong(3,rollback);q.setString(4,suite);
            try(var r=q.executeQuery()) {
                while(r.next()) {
                    var key=new Attempt(r.getString("case_id"),r.getString("mode"),r.getString("execution_mode"),r.getInt("trial"));
                    Boolean mustPass=required.remove(key);
                    if(mustPass==null) continue;
                    if(!baselineHash.equals(r.getString("baseline_hash")) || !candidateHash.equals(r.getString("candidate_hash")))
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"运行版本已变化");
                    String body=r.getString("body");
                    if (!r.getBoolean("complete") || body==null || !RuntimeManifest.sha256(body).equals(r.getString("body_hash"))
                            || !accepted(mustPass,r.getString("status"),body,protocolCases.contains(key.id()))) throw missing();
                    reports.add(r.getLong("seq"));
                }
            }
        }
        if(!required.isEmpty()) throw missing();
        return reports;
    }
}
