package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.RuntimeManifest;
import java.sql.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.autovoice.server.skillmanager.StudioRelease.missing;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** Enforce the minimum regression set in docs/qa/skill-business-cases.md for each release. */
final class StudioReleaseGate {
    private record Attempt(String id,String variant,String mode,int trial) {}
    private static final Set<String> CRITICAL=Set.of("G01","G02","G03","G04","G09","G10","C03","C04","X03","X04");

    private static boolean coverage(EvaluationSuiteStore.Case row) {
        var a=row.assertions();
        return switch(row.caseId()) {
            case "G01","G02","G03","G04" -> "choose_destination".equals(a.path("intent").asText()) && a.has("candidateContains");
            case "G09","X03" -> row.forbidden().contains("maps_weather");
            case "G10" -> row.forbidden().contains("web_search");
            case "C03","C04" -> "none".equals(a.path("intent").asText());
            case "X04" -> a.path("noTools").asBoolean();
            default -> true;
        };
    }

    static Set<Long> check(Connection c,String snapshot,String candidate,long rollback,String suite,String baselineHash,
                           String candidateHash,Draft draft,List<EvaluationSuiteStore.Case> cases) throws SQLException {
        if (!cases.stream().map(EvaluationSuiteStore.Case::caseId).toList().containsAll(CRITICAL)
                || !cases.stream().allMatch(StudioReleaseGate::coverage)) throw missing();
        Set<Long> reports=new HashSet<>();
        if (draft!=null) {
            if (cases.stream().noneMatch(row->!CRITICAL.contains(row.caseId()) && row.group().equals("target")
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
        for(var row:cases) for(String variant:List.of("baseline","candidate")) {
            // The old rule may legitimately lack a new positive. On reversal only that change may disappear.
            boolean oldPositive= !CRITICAL.contains(row.caseId()) && row.group().equals("target")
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
                            || (mustPass && !"通过".equals(r.getString("status")))) throw missing();
                    reports.add(r.getLong("seq"));
                }
            }
        }
        if(!required.isEmpty()) throw missing();
        return reports;
    }
}
