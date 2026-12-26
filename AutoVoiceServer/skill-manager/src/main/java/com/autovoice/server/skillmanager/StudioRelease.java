package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.autovoice.server.skillmanager.StudioController.*;
import static com.autovoice.server.skillmanager.StudioStore.*;

/** One projection builds both the evaluated candidate and the published rule block. */
final class StudioRelease {
    private final SqliteSkillStore store;
    private final ConfigService config;
    private final EvaluationSuiteStore suites;
    private final RuntimeManifestClient runtime;
    private final StudioEvaluationClient evaluations;

    StudioRelease(SqliteSkillStore store,ConfigService config,EvaluationSuiteStore suites,
                  RuntimeManifestClient runtime,StudioEvaluationClient evaluations) {
        this.store=store;
        this.config=config;
        this.suites=suites;
        this.runtime=runtime;
        this.evaluations=evaluations;
    }

    private record Target(String candidate,long rollback,String suite) {}
    private record Projection(Target target, Draft draft, List<Draft> rules, String label,
                              String before,String after,RuntimeManifest baseline,RuntimeManifest candidate) {}

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"版本已变化或运行基线不可比");
    }
    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED,"缺少完整通过的发布评测");
    }
    private static String blocks(List<Draft> rules) {
        return rules.stream().map(StudioRunner::block).collect(Collectors.joining());
    }

    private List<Draft> rollbackRules(long id) throws SQLException,IOException {
        if (id==-1) return List.of();
        try(var c=store.connect();var q=c.prepareStatement("SELECT rules FROM studio_reviews WHERE seq=? AND applied IS NOT NULL")) {
            q.setLong(1,id);
            try(var rows=q.executeQuery()) {
                if(!rows.next()) throw invalid();
                return List.of(JSON.readValue(rows.getString(1),Draft[].class));
            }
        }
    }

    private Projection project(Workspace w,Target target) throws SQLException, IOException {
        var published=List.of(JSON.readValue(store.getSetting("studio_active").orElse("[]"),Draft[].class));
        var next=new ArrayList<>(published);
        String label;
        Draft draft=null;
        if (target.rollback()!=0) {
            next = new ArrayList<>(rollbackRules(target.rollback()));
            label=target.rollback()==-1 ? "撤回全部平台规则" : "回滚至 #"+target.rollback();
        } else {
            draft=w.state().drafts().stream().filter(d->d.id().equals(target.candidate())).findFirst().orElseThrow(StudioStore::invalid);
            var replacement=new Draft(draft.id(),draft.revision(),draft.name(),draft.instructions(),draft.bindings(),List.of());
            int i=0;
            while(i<next.size() && !next.get(i).id().equals(draft.id())) i++;
            if (i==next.size()) next.add(replacement); else next.set(i,replacement);
            label=draft.name()+" v"+draft.revision();
        }
        String base=config.getSystemPrompt();
        String before=ConfigService.compose(base,blocks(published));
        String after=ConfigService.compose(base,blocks(next));
        if (blocks(next).length()+base.length()>60000) throw invalid();
        if (runtime==null || !before.equals(config.gatewayPrompt())) throw conflict();
        var manifest=runtime.verified();
        if (!manifest.validHashes(before)) throw conflict();
        List<Tool> bound;
        try { bound=resolve(next,w.state().tools()); }
        catch(ResponseStatusException outdated) { throw conflict(); }
        for(var tool:bound) {
            var source=manifest.sources().stream().filter(s->tool.source().equals(s.id()) && s.connected()
                    && "llm".equals(s.scope())).findFirst().orElseThrow(StudioRelease::conflict);
            // StudioStore.read already joins the import's configured_at with the current source
            // revision. An import can advance independently when upstream schemas change.
            var spec=tool.spec();
            if (manifest.bindings().stream().anyMatch(b->source.id().equals(b.sourceId())
                    && b.internalTools().contains(spec.name()))) throw conflict();
            var executable=source.tools().stream().filter(t->spec.name().equals(t.name())
                    && t.executionTraits().readOnly()).findFirst().orElseThrow(StudioRelease::conflict);
            if (!Objects.equals(spec.description(),executable.description()) ||
                    !JSON.valueToTree(spec.inputSchema()).equals(JSON.readTree(executable.parametersJson())))
                throw conflict();
        }
        return new Projection(target,draft,List.copyOf(next),label,before,after,manifest,manifest.withPrompt(after));
    }

    StudioRunner.Result evaluate(Workspace w,Request req) throws SQLException,IOException {
        if (!Set.of("replay","model","readonly").contains(Objects.toString(req.executionMode(),""))
                || req.trial()<0 || req.trial()>=("model".equals(req.executionMode())?3:1)) throw invalid();
        var cases=suites.read(req.suiteHash());
        var test=cases.stream().filter(row->row.caseId().equals(req.caseId())).findFirst().orElseThrow(StudioStore::invalid);
        var target=new Target(req.rollback()==0?req.candidate():"",req.rollback(),req.suiteHash());
        var p=project(w,target);
        boolean baseline=req.mode().equals("baseline");
        var manifest=baseline?p.baseline():p.candidate();
        String id=UUID.randomUUID().toString();
        long start=System.nanoTime();
        var actual=evaluations.execute(id,req.mode(),manifest,baseline?p.before():p.after(),test,req.executionMode());
        long duration=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        var grade=StudioRunner.grade(test,actual,manifest.contentHash());
        var events=new ArrayList<StudioRunner.Event>();
        var metadata=JSON.createObjectNode().put("runId",id).put("caseId",test.caseId())
                .put("suiteHash",req.suiteHash()).put("variant",req.mode()).put("executionMode",req.executionMode())
                .put("trial",req.trial()).put("rollback",req.rollback()).put("baselineHash",p.baseline().contentHash())
                .put("candidateHash",p.candidate().contentHash()).put("contentHash",actual.contentHash())
                .put("buildSha",manifest.buildSha()).put("snapshotVersion",manifest.snapshotVersion())
                .put("status",actual.status()).put("device","未采集");
        metadata.put("model",actual.requestHashes()!=null && !actual.requestHashes().isEmpty() ? "已采集" : "未采集");
        metadata.put("protocol",!StudioNavigationEvidence.requested(test) ? "未采集"
                : grade.complete() ? "已核验" : "证据不足");
        metadata.put("onlyMissingPositive",grade.onlyMissingPositive());
        metadata.set("expected",test.assertions());
        metadata.set("requestHashes",JSON.valueToTree(actual.requestHashes()));
        metadata.set("reply",actual.reply());
        metadata.set("timings",JSON.valueToTree(actual.timings()));
        events.add(new StudioRunner.Event("发布评测",0,StudioEvidence.copy(metadata)));
        if (actual.events()!=null) for(var event:actual.events()) {
            if (event!=null) events.add(new StudioRunner.Event(StudioEvidence.mask(Objects.toString(event.kind(),"")),
                    event.round(),StudioEvidence.copy(event)));
        }
        var errors=new ArrayList<>(grade.errors());
        if (actual.reasons()!=null) errors.addAll(actual.reasons());
        String status="timeout".equals(actual.status()) ? "超时" : !grade.complete() ? "运行异常" :
                errors.isEmpty() ? "通过" : "失败";
        var timings=new ArrayList<StudioRunner.Timing>();
        if (actual.timings()!=null) actual.timings().forEach((name,ms)-> {
            if(ms!=null) timings.add(new StudioRunner.Timing(StudioEvidence.mask(name),0,"",status,ms));
        });
        var reply=actual.reply()==null?"":actual.reply().path("text").asText("");
        var result=new StudioRunner.Result(events,StudioEvidence.copy(reply).asText(),status,
                errors.stream().filter(Objects::nonNull).map(StudioEvidence::mask).toList(),duration,timings);
        String body=JSON.writeValueAsString(result);
        try(var c=store.connect()) {
            c.setAutoCommit(false);
            try(var q=c.prepareStatement("INSERT INTO studio_runs VALUES(NULL,?,?,?,?,?,?,?,?,?,?)")) {
                q.setLong(1,System.currentTimeMillis());q.setString(2,w.snapshot());q.setString(3,target.candidate());
                q.setString(4,test.caseId());q.setInt(5,cases.indexOf(test));q.setString(6,req.mode());
                q.setString(7,StudioEvidence.mask(test.input()));q.setString(8,status);q.setLong(9,duration);
                q.setString(10,body);q.executeUpdate();
            }
            try(var q=c.prepareStatement("INSERT INTO studio_evaluations VALUES(last_insert_rowid(),?,?,?,?,?,?,?,?,?)")) {
                q.setString(1,target.suite());q.setString(2,test.caseId());q.setString(3,req.executionMode());q.setInt(4,req.trial());
                q.setLong(5,target.rollback());q.setString(6,p.baseline().contentHash());q.setString(7,p.candidate().contentHash());
                q.setBoolean(8,grade.complete());q.setString(9,RuntimeManifest.sha256(body));q.executeUpdate();
            }
            c.commit();
        }
        return result;
    }

    private Target pending(Connection c, Workspace w,long id) throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT t.candidate,t.rollback_id,t.suite_hash,r.snapshot FROM studio_reviews r
                JOIN studio_release_targets t ON r.seq=t.review_seq WHERE r.seq=? AND r.applied IS NULL
                """)) {
            q.setLong(1,id);
            try(var r=q.executeQuery()) {
                if (!r.next()) throw missing();
                if (!w.snapshot().equals(r.getString(4))) throw conflict();
                return new Target(r.getString(1),r.getLong(2),r.getString(3));
            }
        }
    }

    void review(Connection c, Workspace w,Change change) throws SQLException, IOException {
        long id=change.approve();
        var target=id>0?pending(c,w,id):new Target(change.rollback()==0?change.candidate():"",change.rollback(),change.suiteHash());
        if (id>0 && change.suiteHash()!=null && !target.suite().equals(change.suiteHash())) throw conflict();
        var rows=suites.read(target.suite());
        var p=project(w,target);
        var reportIds=StudioReleaseGate.check(c,w.snapshot(),target.candidate(),target.rollback(),target.suite(),
                p.baseline().contentHash(),p.candidate().contentHash(),p.draft(),rows);
        if (evaluations==null || !evaluations.healthy(p.baseline().buildSha())) throw missing();
        if (id>0) {
            verifyReview(c,id,p,reportIds);
            approve(c,id,p);
        } else {
            submit(c,w,p,reportIds);
        }
    }

    private void submit(Connection c,Workspace w,Projection p,Set<Long> reports) throws SQLException,IOException {
        long id;
        try(var q=c.prepareStatement("INSERT INTO studio_reviews VALUES(NULL,?,?,?,?,NULL) RETURNING seq")) {
            q.setLong(1,System.currentTimeMillis());q.setString(2,w.snapshot());q.setString(3,p.label());
            q.setString(4,JSON.writeValueAsString(p.rules()));
            try(var r=q.executeQuery()){ r.next();id=r.getLong(1); }
        }
        try(var q=c.prepareStatement("""
                INSERT INTO studio_release_targets (review_seq,candidate,rollback_id,baseline_hash,candidate_hash,suite_hash,target_ids)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            q.setLong(1,id);q.setString(2,p.target().candidate());q.setLong(3,p.target().rollback());
            q.setString(4,p.baseline().contentHash());q.setString(5,p.candidate().contentHash());
            q.setString(6,p.target().suite());q.setString(7,targetIds(p));q.executeUpdate();
        }
        try(var q=c.prepareStatement("INSERT INTO studio_review_evidence VALUES(?,?,?,?,?)")) {
            q.setLong(1,id);q.setString(3,p.baseline().contentHash());q.setString(4,p.candidate().contentHash());
            q.setString(5,p.target().suite());
            for(long seq:reports){q.setLong(2,seq);q.addBatch();}
            q.executeBatch();
        }
    }

    private String targetIds(Projection p) throws IOException {
        var status=runtime.status();
        if (!"active".equals(status.state()) || status.instances().isEmpty() || status.instances().stream().anyMatch(
                i->!p.baseline().contentHash().equals(i.contentHash()) || !"active".equals(i.state()))) throw conflict();
        return JSON.writeValueAsString(status.instances().stream().map(RuntimeManifestClient.Receipt::instanceId).sorted().toList());
    }

    private void verifyReview(Connection c,long id,Projection p,Set<Long> reports) throws SQLException,IOException {
        var linked=new HashSet<Long>();
        String targetIds=targetIds(p);
        try(var q=c.prepareStatement("""
                SELECT e.run_seq,r.rules,t.target_ids FROM studio_review_evidence e JOIN studio_reviews r ON r.seq=e.review_seq
                JOIN studio_release_targets t ON t.review_seq=r.seq WHERE r.seq=?
                AND e.baseline_hash=? AND e.candidate_hash=? AND e.suite_hash=?
                AND t.baseline_hash=e.baseline_hash AND t.candidate_hash=e.candidate_hash AND t.suite_hash=e.suite_hash
                """)) {
            q.setLong(1,id);q.setString(2,p.baseline().contentHash());q.setString(3,p.candidate().contentHash());
            q.setString(4,p.target().suite());
            String expectedRules=JSON.writeValueAsString(p.rules());
            try(var r=q.executeQuery()) {
                while(r.next()) {
                    if(!expectedRules.equals(r.getString(2)) || !targetIds.equals(r.getString(3))) throw conflict();
                    linked.add(r.getLong(1));
                }
            }
        }
        if(!reports.equals(linked)) throw missing();
    }

    private void approve(Connection c,long id,Projection p) throws SQLException,IOException {
        try(var q=c.prepareStatement("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)")){
            for(var entry:Map.of("studio_active",JSON.writeValueAsString(p.rules()),"studio_prompt",blocks(p.rules()),
                    "studio_release",Long.toString(id)).entrySet()) {
                q.setString(1,entry.getKey()); q.setString(2,entry.getValue());q.executeUpdate();
            }
        }
        try(var q=c.prepareStatement("UPDATE studio_reviews SET applied=? WHERE seq=? AND applied IS NULL")) {
            q.setLong(1,System.currentTimeMillis());q.setLong(2,id);
            if(q.executeUpdate()!=1) throw conflict();
        }
    }

    void refreshReceipts(long id) throws SQLException,IOException {
        if(runtime==null || id<=0) return;
        var status=runtime.status();
        try(var c=store.connect();var q=c.prepareStatement("SELECT candidate_hash,target_ids FROM studio_release_targets WHERE review_seq=?")) {
            q.setLong(1,id);
            String expected;
            List<String> ids;
            try(var r=q.executeQuery()){
                if(!r.next())return;
                expected=r.getString(1);
                ids=List.of(JSON.readValue(r.getString(2),String[].class));
            }
            var result=observe(expected,ids,status);
            try(var update=c.prepareStatement("""
                    UPDATE studio_release_targets SET status=?,instances=? WHERE review_seq=?
                    AND (SELECT value FROM settings WHERE key='studio_release')=?
                    """)) {
                update.setString(1,result.state());update.setString(2,JSON.writeValueAsString(result.receipts()));
                update.setLong(3,id);update.setString(4,Long.toString(id));update.executeUpdate();
            }
        }
    }

    private record Observation(String state,List<RuntimeManifestClient.Receipt> receipts) {}

    private static Observation observe(String expected,List<String> ids,RuntimeManifestClient.Status status) {
        var receipts=new ArrayList<>(status.instances());
        for (var target:ids) if(receipts.stream().noneMatch(i->target.equals(i.instanceId())))
            receipts.add(new RuntimeManifestClient.Receipt(target,"unverified","",0,"","missing_instance"));
        long matches=receipts.stream().filter(i->"active".equals(i.state()) && expected.equals(i.contentHash())).count();
        String state=matches==receipts.size() && matches>0 && "active".equals(status.state()) ? "active" :
                matches>0 || "partial".equals(status.state()) ? "partial" :
                "unverified".equals(status.state()) ? "unverified":"pending";
        return new Observation(state,List.copyOf(receipts));
    }

    List<Review> reviews() throws SQLException,IOException {
        long current=Long.parseLong(store.getSetting("studio_release").orElse("0"));
        var status=runtime!=null && current>0 ? runtime.status() : null;
        var list=new ArrayList<Review>();
        try(var c=store.connect();var st=c.createStatement();var rows=st.executeQuery("""
                SELECT r.*,t.suite_hash,t.baseline_hash,t.candidate_hash,t.status,t.instances,t.target_ids,
                    (SELECT json_group_array(run_seq ORDER BY run_seq) FROM studio_review_evidence
                     WHERE review_seq=r.seq) AS report_ids FROM studio_reviews r
                LEFT JOIN studio_release_targets t ON t.review_seq=r.seq ORDER BY r.seq DESC LIMIT 100
                """)) {
            while(rows.next()) {
                var observed=status!=null && current==rows.getLong("seq") && rows.getString("target_ids")!=null
                        ? observe(rows.getString("candidate_hash"),
                            List.of(JSON.readValue(rows.getString("target_ids"),String[].class)),status)
                        : new Observation(Objects.toString(rows.getString("status"),"unverified"),List.of(JSON.readValue(
                            Objects.toString(rows.getString("instances"),"[]"),RuntimeManifestClient.Receipt[].class)));
                list.add(new Review(rows.getLong("seq"),rows.getLong("created"),rows.getString("snapshot"),
                    rows.getString("label"),rows.getLong("applied"),List.of(JSON.readValue(rows.getString("rules"),Draft[].class)),
                    rows.getString("suite_hash"),rows.getString("baseline_hash"),rows.getString("candidate_hash"),
                    observed.state(),observed.receipts(),List.of(JSON.readValue(rows.getString("report_ids"),Long[].class))));
            }
        }
        return list;
    }
}
