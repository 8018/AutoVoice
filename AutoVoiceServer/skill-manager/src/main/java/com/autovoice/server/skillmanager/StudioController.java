package com.autovoice.server.skillmanager;

import com.autovoice.server.llm.DeepSeekLlmProvider;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static com.autovoice.server.skillmanager.StudioStore.*;

@RestController
@RequestMapping("/api/admin/studio")
public class StudioController {
    private final StudioStore studio;
    private final SqliteSkillStore store;
    private final McpDiscoveryClient discovery;
    private final ConfigService config;
    private final StudioRunner runner;
    private final EvaluationSuiteStore suites;
    private final StudioRelease releases;
    private final Semaphore slots = new Semaphore(2);

    StudioController(StudioStore studio, SqliteSkillStore store, McpDiscoveryClient discovery, ConfigService config, String key) {
        this(studio,store,discovery,config,key,null,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public StudioController(StudioStore studio, SqliteSkillStore store, McpDiscoveryClient discovery,
                            ConfigService config, @Value("${SKILL_EVAL_DEEPSEEK_API_KEY:}") String key,
                            RuntimeManifestClient runtime, StudioEvaluationClient evaluations) {
        this.suites=new EvaluationSuiteStore(store);
        this.releases=new StudioRelease(store,config,suites,runtime,evaluations);
        this.studio=studio;
        this.store=store;
        this.discovery=discovery;
        this.config=config;
        this.runner=key.isBlank()?null:new StudioRunner(key,DeepSeekLlmProvider.DEFAULT_ENDPOINT);
    }

    public record Workspace(State state,String snapshot) {}

    private final GatewayProbe gateway=new GatewayProbe("ws://127.0.0.1:8090/ws");

    record Report(long seq,long created,String snapshot,String candidate,String owner,int index,String mode,
                  String input,String status,long elapsedMs,String suiteHash,String caseId,String executionMode,
                  int trial,long rollback) {}
    void record(Request r,String input,StudioRunner.Result result) throws SQLException,IOException {
        try(var c=store.connect();var q=c.prepareStatement("INSERT INTO studio_runs VALUES(NULL,?,?,?,?,?,?,?,?,?,?)")){
            q.setLong(1,System.currentTimeMillis());
            q.setString(2,r.snapshot());q.setString(3,r.candidate());q.setString(4,r.owner());q.setInt(5,r.index());
            q.setString(6,r.mode());q.setString(7,StudioEvidence.mask(input));q.setString(8,result.status());
            q.setLong(9,result.elapsedMs());q.setString(10,JSON.writeValueAsString(result));
            q.executeUpdate();
        }
    }
    @GetMapping("/reports")
    public List<Report> reports(@RequestParam(defaultValue="9223372036854775807") long before) throws SQLException {
        var reports=new ArrayList<Report>();
        try(var c=store.connect();var q=c.prepareStatement("""
                SELECT seq,created,snapshot,candidate,owner,idx,mode,input,status,elapsed,
                       suite_hash,case_id,execution_mode,trial,rollback_id
                FROM studio_runs LEFT JOIN studio_evaluations ON run_seq=seq
                WHERE seq<? ORDER BY seq DESC LIMIT 100
                """)){
            q.setLong(1,before);
            try(var r=q.executeQuery()){
                while(r.next()) reports.add(new Report(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                        r.getString(5),r.getInt(6),r.getString(7),r.getString(8),r.getString(9),r.getLong(10),
                        r.getString(11),r.getString(12),r.getString(13),r.getInt(14),r.getLong(15)));
            }
        }
        return reports;
    }
    @GetMapping("/reports/{id}")
    public com.fasterxml.jackson.databind.JsonNode detail(@PathVariable long id) throws SQLException,IOException {
        try(var c=store.connect();var q=c.prepareStatement("SELECT body FROM studio_runs WHERE seq=?")){
            q.setLong(1,id);
            try(var r=q.executeQuery()){if(r.next())return JSON.readTree(r.getString(1));}
        }
        throw invalid();
    }

    record Review(long seq,long created,String snapshot,String label,long applied,List<Draft> rules,
                  String suiteHash,String baselineHash,String candidateHash,String status,
                  List<RuntimeManifestClient.Receipt> instances,List<Long> reportIds) {}
    record Change(String snapshot,String candidate,long rollback,long approve,String suiteHash) {
        Change(String snapshot,String candidate,long rollback,long approve) { this(snapshot,candidate,rollback,approve,null); }
    }

    @PostMapping("/suites")
    public EvaluationSuiteStore.Suite freeze(@RequestBody com.fasterxml.jackson.databind.JsonNode suite)
            throws SQLException,IOException {
        return suites.save(suite);
    }

    @GetMapping("/suites/{hash}")
    public EvaluationSuiteStore.Suite suite(@PathVariable String hash) throws SQLException,IOException {
        return new EvaluationSuiteStore.Suite(hash,suites.read(hash).stream().map(EvaluationSuiteStore.Case::caseId).toList());
    }

    @ExceptionHandler(EvaluationSuiteStore.InvalidRow.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,Object> invalidRow(EvaluationSuiteStore.InvalidRow error) {
        return Map.of("row",error.row,"message",error.getMessage());
    }

    @GetMapping("/reviews")
    public List<Review> reviews() throws SQLException,IOException { return releases.reviews(); }

    @PostMapping("/reviews")
    public synchronized Workspace review(@RequestBody Change change) throws SQLException,IOException {
        try(var c=store.connect();var st=c.createStatement()) {
            c.setAutoCommit(false);
            st.executeUpdate("UPDATE studio_reviews SET applied=applied WHERE 0");
            var w=state();
            if (!w.snapshot().equals(change.snapshot())) throw new ResponseStatusException(HttpStatus.CONFLICT);
            releases.review(c,w,change);
            c.commit();
        }
        if (change.approve()>0) {
            config.refreshRules();
            releases.refreshReceipts(change.approve());
        }
        return state();
    }

    private StudioRunner.Result probe(String input) throws IOException {
        var allowed=Set.of("builtin-datetime","builtin-web-search","amap-maps");
        if(store.findAll(true).stream().anyMatch(v->"llm".equals(v.scope())&&!allowed.contains(v.id())))throw invalid();
        String token=JSON.readTree(Objects.toString(System.getenv("AUTOVOICE_GATEWAY_AUTH_DEVICES"),"{}")).path("demo-1").asText("");
        if(token.isBlank())throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return gateway.test(input,token);
    }

    @GetMapping
    public Workspace state() throws SQLException,IOException {
        var state=studio.read(runner!=null);
        return new Workspace(state,fingerprint(new Snapshot(state,config.getSystemPrompt(),store.getSetting("studio_release").orElse("0"),store.findAll(false).stream().map(v->v.id()+"@"+v.updatedAt()+":"+v.enabled()).sorted().toList())));
    }

    @PostMapping("/import/{id}")
    public Workspace scan(@PathVariable String id) throws SQLException,IOException {
        var source=store.findById(id);
        if (source==null || !"llm".equals(source.scope())) throw invalid();
        // The built-in server protects tools/call, but initialize and tools/list are public.
        // Never resolve or send its service credential for catalog discovery.
        boolean publicListing = BuiltinWebSearchSeeder.ID.equals(source.id())
                && source.mcpUrl().matches("http://127[.]0[.]0[.]1:[0-9]+" + WebSearchMcpController.PATH);
        if (!publicListing && !source.authHeader().isBlank() && (source.authValue().startsWith("env:")
                || source.authValue().startsWith("file:"))) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        List<ToolInfo> tools;
        try {
            tools=discovery.discover(source.mcpUrl(),publicListing ? "" : source.authHeader(),
                    publicListing ? "" : source.authValue());
        }
        catch (IOException | RuntimeException ex) { throw new ResponseStatusException(HttpStatus.BAD_GATEWAY); }
        studio.importTools(source,tools);
        return state();
    }

    @PostMapping("/drafts")
    public Draft save(@RequestBody Draft draft) throws SQLException,IOException { return studio.save(draft); }

    public record Request(String snapshot,String candidate,String owner,int index,String mode,String suiteHash,
                          String caseId,String executionMode,int trial,long rollback) {
        Request(String snapshot,String candidate,String owner,int index,String mode) {
            this(snapshot,candidate,owner,index,mode,null,null,null,0,0);
        }
    }
    private record Snapshot(State state,String system,String release,List<String> services) {}

    private String fingerprint(Snapshot snapshot) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(snapshot)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    @PostMapping("/evaluate")
    public StudioRunner.Result evaluate(@RequestBody Request req) throws IOException,SQLException {
        var snap=state();
        if (!snap.snapshot().equals(req.snapshot())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if ("baseline".equals(req.mode()) || "candidate".equals(req.mode())) {
            if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            try {
                var result=releases.evaluate(snap,req);
                if (!state().snapshot().equals(req.snapshot())) throw new ResponseStatusException(HttpStatus.CONFLICT);
                return result;
            } finally { slots.release(); }
        }
        if ("navigation".equals(req.mode())) {
            if(req.index()<0 || req.index()>=GatewayProbe.INPUTS.size() || !"G".equals(req.owner()) || !"G".equals(req.candidate()))throw invalid();
            if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            try {
                String input=GatewayProbe.INPUTS.get(req.index());
                var result=probe(input);
                record(req,input,result);
                return result;
            }finally{slots.release();}
        }
        if (runner==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var drafts=snap.state().drafts();
        var target=drafts.stream().filter(d->d.id().equals(req.candidate())).findFirst().orElseThrow(StudioStore::invalid);
        var owner=drafts.stream().filter(d->d.id().equals(req.owner())).findFirst().orElseThrow(StudioStore::invalid);
        if (req.index()<0 || req.index()>=owner.examples().size()) throw invalid();
        List<Draft> active=switch(Objects.toString(req.mode(),"")) {
            case "single","readonly" -> {
                if (!owner.id().equals(target.id())) throw invalid();
                yield List.of(target);
            }
            case "before" -> drafts.stream().filter(d->!d.id().equals(target.id())).toList();
            case "after" -> drafts;
            case "gateway" -> List.of();
            default -> throw invalid();
        };
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        try {
            var example=owner.examples().get(req.index());
            if("gateway".equals(req.mode())&&!example.forbiddenTool().isBlank())throw invalid();
            var result="gateway".equals(req.mode())?probe(example.input()):
                    runner.evaluate(config.getSystemPrompt(),active,snap.state().tools(),example,
                            "readonly".equals(req.mode())?(tool,args)->{
                                var source=store.findById(tool.source());
                                if(source==null || !state().snapshot().equals(snap.snapshot()))throw invalid();
                                return discovery.read(source,tool.spec().name(),args);
                            }:null);
            record(req,example.input(),result);
            return result;
        } finally { slots.release(); }
    }
}
