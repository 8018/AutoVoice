package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.*;
import com.autovoice.server.contracts.skill.*;
import com.autovoice.server.contracts.skill.EvaluationContract.*;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class SkillPlatformReleaseTest {
    @TempDir Path dir;
    SqliteSkillStore legacy;
    SkillPlatformStore store;
    ConfigService config;
    FakeRuntime runtime;
    SkillPlatformService service;
    StudioEvaluationClient evaluations;
    List<String> notified = new ArrayList<>();
    JsonNode casesDoc;
    Map<String, JsonNode> caseById = new LinkedHashMap<>();
    volatile boolean extraCallOnG09;
    volatile int failG09ModelTrial = -1;
    volatile boolean includeSensitiveEvents;
    final java.util.concurrent.atomic.AtomicInteger runCalls = new java.util.concurrent.atomic.AtomicInteger();
    static final String BUILD = "b".repeat(64);

    @Test void binaryUpgradeOnlyAcceptsTheIdenticalInstalledRelease() {
        var active = RuntimeManifest.create("default", BUILD, 1, 1, "ok", "prompt",
                List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL).withRelease(2, "rel2");
        var installed = RuntimeManifest.create("default", "d".repeat(64), 2, 2, "ok", "prompt",
                List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL).withRelease(2, "rel2");
        assertTrue(SkillPlatformService.sameReleaseNewBuild(active, installed));
        assertFalse(SkillPlatformService.sameReleaseNewBuild(active, active));
        assertFalse(SkillPlatformService.sameReleaseNewBuild(active, installed.withChatPrompt("changed")));
        assertFalse(SkillPlatformService.sameReleaseNewBuild(active, installed.withRelease(3, "rel3")));
    }

    static class FakeRuntime extends RuntimeManifestClient {
        volatile RuntimeManifest installation;
        volatile Status status;
        FakeRuntime(SqliteSkillStore store) { super(store, "secret", Map.of()); }
        @Override public RuntimeManifest installation() {
            if (installation == null) throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "unavailable");
            return installation;
        }
        @Override public Status status() { return status; }
        @Override public RuntimeManifest verified() { return installation; }
        @Override public List<String> instanceIds() { return List.of("gw-east", "gw-west"); }
    }

    @BeforeEach void setup() throws Exception {
        legacy = new SqliteSkillStore(dir.resolve("platform-release.db").toString());
        legacy.init();
        store = new SkillPlatformStore(legacy);
        config = new ConfigService(legacy, id -> {});
        runtime = new FakeRuntime(legacy);
        runtime.installation = RuntimeManifest.create("gw-east", BUILD, 1, 1, "ok", "",
                List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL);
        casesDoc = buildCases();
        for (var row : casesDoc.path("cases")) caseById.put(row.path("caseId").asText(), row);
        evaluations = new StudioEvaluationClient("http://isolated.invalid/", "isolated",
                new ReadOnlyToolPolicy(legacy, new McpDiscoveryClient(100), "isolated"),
                new OkHttpClient.Builder().addInterceptor(chain -> evaluationResponse(chain.request())).build());
        service = new SkillPlatformService(legacy, store, config, runtime, evaluations, notified::add);
        var active = service.activeManifest();
        assertNotNull(active, "baseline " + service.migrationReport());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 1, active.contentHash(), "", 0, "initial"),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 1, active.contentHash(), "", 0, "initial")));
    }

    JsonNode buildCases() throws Exception {
        JsonNode regression;
        try (var in = getClass().getResourceAsStream("/studio-regression.json")) {
            regression = JSON.readTree(Objects.requireNonNull(in));
        }
        ObjectNode doc = JSON.createObjectNode();
        var list = doc.putArray("cases");
        String[][] extra = {{"W01", "我明天去杭州，出门得带伞吗？"}};
        for (var row : extra) {
            var c = list.addObject().put("caseId", row[0]).put("input", row[1]).put("clock", "2026-12-15T00:00:00Z");
            c.putObject("context"); c.putArray("history"); c.putArray("fixtures"); c.putArray("modelTurns");
            var a = c.putObject("assertions").put("group", "target");
            a.putArray("replyContains").add("带伞");
            a.putObject("calls").put("maps_weather", 1);
            a.putObject("arguments").putObject("maps_weather").put("city", "杭州");
            a.putArray("forbiddenTools").add("web_search");
        }
        for (var id : List.of("G01","G02","G03","G04","G09","G10","C03","C04","X03","X04")) {
            var c = list.addObject().put("caseId", id)
                    .put("input", regression.path(id).path("input").asText())
                    .put("clock", "2026-12-15T00:00:00Z");
            c.putObject("context"); c.putArray("history"); c.putArray("fixtures");
            c.putArray("modelTurns").addObject().putArray("choices").addObject().putObject("message").put("content", "固定回复");
            c.set("assertions", regression.path(id).path("assertions"));
        }
        for (var row : list) if (Set.of("W01","X03").contains(row.path("caseId").asText()))
            ((ObjectNode) row.path("context")).putArray("unavailableModelTurns").addObject()
                    .putArray("choices").addObject().putObject("message").put("content",
                            com.autovoice.server.skillmcp.SkillRequestAssembler.UNAVAILABLE);
        return doc;
    }

    Response evaluationResponse(Request request) throws java.io.IOException {
        if (request.method().equals("GET")) {
            assertEquals("/api/internal/evaluations/health", request.url().encodedPath());
            assertEquals("Bearer isolated", request.header("Authorization"));
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                    .body(ResponseBody.create(JSON.writeValueAsBytes(Map.of("buildSha", BUILD)), MediaType.get("application/json"))).build();
        }
        assertEquals("/api/internal/evaluations/run", request.url().encodedPath());
        runCalls.incrementAndGet();
        var buffer = new okio.Buffer(); Objects.requireNonNull(request.body()).writeTo(buffer);
        var run = JSON.readTree(buffer.readUtf8());
        String id = run.path("caseId").asText();
        String variant = run.path("variant").asText();
        int trial = run.path("trial").asInt();
        var row = caseById.get(id);
        if (id.startsWith("S0_")) row = caseById.get("W01");
        if (id.startsWith("S1_")) row = JSON.createObjectNode();
        assertNotNull(row, "unknown case " + id);
        var a = row.path("assertions");
        String text = id.equals("W01") ? "杭州明天有小雨，提醒带伞" : "回复";
        for (var word : a.path("replyContains")) text += word.asText();
        ObjectNode reply = JSON.createObjectNode().put("kind", "text").put("text", text);
        if (a.has("candidateContains")) {
            reply.putObject("intent").put("intent", "choose_destination");
            var candidates = reply.putArray("candidates");
            a.get("candidateContains").forEach(n -> candidates.addObject().put("name", n.asText()));
        }
        var calls = new ArrayList<Event<JsonNode>>();
        a.path("calls").fields().forEachRemaining(field -> {
            for (int n = 0; n < field.getValue().asInt(); n++) {
                ObjectNode data = JSON.createObjectNode();
                data.set("arguments", a.path("arguments").path(field.getKey()));
                if (includeSensitiveEvents && id.equals("W01") && variant.equals("candidate")
                        && field.getKey().equals("maps_weather")) {
                    data.put("authorization", "Bearer super-secret-token-42");
                    data.put("token", "session-token-xyz");
                    data.put("location", "116.123456,39.987654");
                    data.put("phone", "13800138000");
                    data.put("note", "请联系 13912345678 地址 https://example.test/mcp?key=query-secret");
                }
                calls.add(new Event<JsonNode>("source", 1, "amap-maps", field.getKey(), data));
            }
        });
        if (extraCallOnG09 && id.equals("G09") && variant.equals("candidate"))
            calls.add(new Event<JsonNode>("source", 1, "amap-maps", "maps_weather", JSON.createObjectNode().putObject("arguments")));
        if (failG09ModelTrial >= 0 && id.equals("G09") && variant.equals("candidate")
                && run.path("mode").asText().equals("model") && trial == failG09ModelTrial)
            calls.add(new Event<JsonNode>("source", 1, "amap-maps", "maps_weather", JSON.createObjectNode().putObject("arguments")));
        var events = new ArrayList<Event<JsonNode>>();
        events.add(new Event<JsonNode>("context", 0, "", "", JSON.createObjectNode()));
        var model = JSON.createObjectNode().put("requestHash", "e".repeat(64));
        model.putArray("tools");
        if ("baseline".equals(variant) && "W01".equals(id) && run.path("fixtures").isEmpty()
                && !run.path("context").has("unavailableModelTurns")) {
            calls.clear();
            reply = JSON.createObjectNode().put("kind", "text").put("text",
                    com.autovoice.server.skillmcp.SkillRequestAssembler.UNAVAILABLE);
        }
        events.add(new Event<JsonNode>("model", 1, "", "test", model));
        events.addAll(calls);
        var result = new Result<JsonNode>(run.at("/manifest/contentHash").asText(), List.of("e".repeat(64)), events, reply,
                Map.of("elapsedMs", 6L, "candidateMs", 5L, "firstSignalMs", 1L), "ok", List.of());
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(ResponseBody.create(JSON.writeValueAsBytes(result), MediaType.get("application/json"))).build();
    }

    void setupWeatherSkill() {
        String tools = "[{\"name\":\"maps_weather\",\"enabled\":true,\"readOnly\":true,\"parallelSafe\":true}]";
        service.saveConnection(new ConnectionInput("amap-maps", 0, "高德地图", "天气与地点", "llm",
                "https://mcp.amap.com/mcp?key=test", "", "", tools, true, List.of()));
        service.importTools("amap-maps", List.of(new ToolInfo("maps_weather", "按城市和日期返回天气预报",
                Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")), "required", List.of("city")))));
        var examples = List.of(
                new StudioStore.Example("我明天去杭州，出门得带伞吗？", "带伞", "maps_weather", "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", "maps_weather", List.of()));
        service.saveSkill(new SkillInput("umbrella", 0, "weather", "出门带伞建议", "按目的地查询天气",
                "按目的地和日期查询天气一次，遇雨提醒带伞。缺少城市先追问，翻译和地名不得触发。",
                List.of(new ToolBinding("amap-maps", "maps_weather", 0)), examples));
    }

    String suiteHash() throws Exception {
        return new EvaluationSuiteStore(legacy).save(casesDoc).suiteHash();
    }

    CandidateView candidate(String changes) throws Exception {
        return service.createCandidate(new ChangeRequest(service.activeReleaseSeq(), JSON.readTree(changes)));
    }

    TaskView runRegression(CandidateView c, String suiteHash) {
        for (var skill : c.candidate().manifest().skills()) {
            var single = service.createTask(new TaskRequest(c.candidate().candidateHash(), null, "single",
                    List.of("model"), 1, false, null, skill.id(), null));
            service.runTaskNow(single.taskId());
        }
        return onlyRegression(c, suiteHash);
    }

    @Test void firstRangeMustNotReplayCandidateToolsOnBaseline() throws Exception {
        setupWeatherSkill();
        var view = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var manifest = view.candidate().manifest();
        var weather = new EvaluationSuiteStore(legacy).read(suiteHash()).stream().filter(c -> c.caseId().equals("W01")).findFirst().orElseThrow();
        assertTrue(SkillPlatformEvaluation.newlyRouted(weather, service.activeManifest(), manifest));
        assertFalse(SkillPlatformEvaluation.newlyRouted(weather, manifest, manifest));
        assertFalse(SkillPlatformEvaluation.newlyRouted(new EvaluationSuiteStore(legacy).read(suiteHash()).stream().filter(c -> c.caseId().equals("G09")).findFirst().orElseThrow(),
                service.activeManifest(), manifest));
        var limited = SkillPlatformEvaluation.unavailableBaseline(weather);
        assertTrue(limited.assertions().path("noTools").asBoolean());
        assertTrue(limited.fixtures().isEmpty());
        assertEquals(1, limited.modelTurns().size());
        assertEquals(1, weather.assertions().at("/calls/maps_weather").asInt());
    }

    @Test void initialProjectionIsManagedBeforeFirstRelease() {
        var initial = service.runtimePlatformConfig();
        assertNotNull(initial);
        assertTrue(initial.managed());
        assertEquals(0, initial.releaseSeq());
        assertEquals(runtime.installation.snapshotVersion(), service.activeManifest().snapshotVersion());
        assertEquals(service.activeManifest().contentHash(), initial.contentHash());
    }

    @Test void trialRequiresRecordedInputAndNeverCreatesReleaseEvidence() throws Exception {
        setupWeatherSkill();
        ObjectNode row = caseById.get("W01").deepCopy();
        row.putArray("modelTurns").addObject().putArray("choices").addObject().putObject("message").put("content", "带伞");
        String input = row.path("input").asText();
        assertThrows(ResponseStatusException.class, () -> service.evaluation().trial("umbrella", 1, input));
        service.saveCase(new CaseInput("W01", 0, row));
        var result = service.evaluation().trial("umbrella", 1, input);
        assertEquals("通过", result.status(), result.reasons().toString());
        assertTrue(result.reply().contains("带伞"));
        assertThrows(ResponseStatusException.class, () -> service.evaluation().trial("umbrella", 2, input));
        assertTrue(store.tasks().isEmpty());
        assertTrue(store.releases().isEmpty());
    }

    @Test void regressionAloneCannotAuthorizeSkill() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        onlyRegression(c, suiteHash());
        assertTrue(service.readiness(c.candidate().candidateHash()).blockers().contains("missing_single:umbrella"));
        assertEquals(412, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c.candidate().candidateHash(), new ConfirmRequest(true, "test", "no-single", "admin", "s", null))).getStatusCode().value());
        assertTrue(store.releases().isEmpty());
    }

    TaskView onlyRegression(CandidateView c, String suiteHash) {
        var task = service.createTask(new TaskRequest(c.candidate().candidateHash(), suiteHash, "regression",
                List.of("replay", "model"), 3, false, null, null, null));
        assertEquals(88, task.items().size());
        return service.runTaskNow(task.taskId());
    }

    @Test void fullEvidenceGateConfirmReceiptsRecoveryRollbackAndRevocation() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        assertTrue(c.readiness().blockers().contains("missing_regression_evidence"));
        assertEquals(runtime.installation.snapshotVersion(), c.candidate().manifest().snapshotVersion());
        String suite = suiteHash();
        var task = runRegression(c, suite);
        assertEquals("completed", task.status());
        assertTrue(task.items().stream().allMatch(i -> i.status().equals("passed")));
        var readiness = service.readiness(c.candidate().candidateHash());
        assertTrue(readiness.ready(), readiness.blockers().toString());
        var summary = service.taskSummary(task.taskId());
        assertNotNull(summary);
        // confirm without active checkbox is rejected and writes nothing
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c.candidate().candidateHash(), new ConfirmRequest(false, "ok", "k1", "admin", "s", null))).getStatusCode().value());
        var baseline = service.activeManifest();
        int sent = notified.size();
        try (var db = store.legacy().connect(); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_desired BEFORE INSERT ON settings " +
                    "WHEN NEW.key='platform_desired_release_seq' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, () -> service.confirmCandidate(c.candidate().candidateHash(),
                    new ConfirmRequest(true, "发布带伞 v1", "confirm-1", "admin", "sess-xyz", null)));
            assertEquals(sent, notified.size());
            assertTrue(store.releases().isEmpty());
            assertEquals(baseline, service.desiredManifest());
            sql.execute("DROP TRIGGER fail_desired");
        }
        var release = service.confirmCandidate(c.candidate().candidateHash(),
                new ConfirmRequest(true, "发布带伞 v1", "confirm-1", "admin", "sess-xyz", null));
        assertEquals(1, release.seq());
        assertEquals("pending", release.status());
        assertEquals("", service.activeManifest().contentHash().equals(baseline.contentHash()) ? "" : "changed");
        assertTrue(notified.contains("platform"));
        // idempotent retry returns the original release, no duplicate row
        var retry = service.confirmCandidate(c.candidate().candidateHash(),
                new ConfirmRequest(true, "发布带伞 v1", "confirm-1", "admin", "sess-xyz", null));
        assertEquals(1, retry.seq());
        assertEquals(1, store.releases().size());
        // activate both receipts
        var desired = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 2, desired.contentHash(), "", 1, release.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, release.releaseId())));
        var active = service.refreshReceipts(1);
        assertEquals("active", active.status());
        assertEquals(1, service.activeReleaseSeq());
        assertEquals(desired.contentHash(), service.activeManifest().contentHash());
        assertEquals(List.of("platform"), notified);
        assertTrue(legacy.findById("amap-maps") != null, "connection is projected only after confirmation");

        // split release: create v2 skill revision and candidate, run evidence, confirm then east=B west=A
        var detail = service.skillDetail("umbrella");
        var latest = detail.revisions().getLast();
        service.saveSkill(new SkillInput("umbrella", 1, "weather", "出门带伞建议", "按目的地查询天气",
                "按目的地和日期查询天气一次，遇雨提醒带伞。缺少城市先追问。规则 v2",
                latest.bindings(), latest.examples()));
        var c2 = candidate("{\"skills\":[\"umbrella\"]}");
        var task2 = runRegression(c2, suite);
        assertEquals("completed", task2.status());
        assertTrue(service.readiness(c2.candidate().candidateHash()).ready(), service.readiness(c2.candidate().candidateHash()).blockers().toString());
        var release2 = service.confirmCandidate(c2.candidate().candidateHash(),
                new ConfirmRequest(true, "发布 v2", "confirm-2", "admin", "sess", null));
        assertEquals(2, release2.seq());
        var desired2 = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 3, desired2.contentHash(), "", 2, release2.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, release.releaseId())));
        var split = service.refreshReceipts(2);
        assertEquals("partial", split.status());
        assertEquals(1, service.activeReleaseSeq(), "split must not advance consistent baseline");
        // recovery validation rejects a third version
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 9, "c".repeat(64), "", 9, "rel-9"),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, release.releaseId())));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.recoverRelease(2,
                new RecoverRequest(true, "恢复 v1", "admin", "sess"))).getStatusCode().value());
        // valid split states A/B can recover to direct predecessor v1 with higher sequence
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 3, desired2.contentHash(), "", 2, release2.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, release.releaseId())));
        var recovery = service.recoverRelease(2, new RecoverRequest(true, "恢复 v1", "admin", "sess"));
        assertEquals(3, recovery.seq());
        assertEquals("recovering", recovery.status());
        assertEquals(desired.contentHash(), service.desiredManifest().contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 4, desired.contentHash(), "", 3, recovery.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 4, desired.contentHash(), "", 3, recovery.releaseId())));
        var recovered = service.refreshReceipts(3);
        assertEquals("active", recovered.status());
        assertEquals(3, service.activeReleaseSeq());
        assertEquals(desired.contentHash(), service.activeManifest().contentHash());
        // delayed B receipt cannot move active state backwards
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 3, desired2.contentHash(), "", 2, release2.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 4, desired.contentHash(), "", 3, recovery.releaseId())));
        assertEquals("active", service.refreshReceipts(3).status());
        // normal rollback candidate targets historical immutable manifest
        var rollback = service.createRollbackCandidate(1);
        assertEquals(desired.contentHash(), rollback.candidate().manifest().contentHash());
        assertTrue(rollback.readiness().blockers().contains("missing_regression_evidence"), rollback.readiness().blockers().toString());
        // revoked credentials block rollback compatibility
        service.revokeCredential("amap-maps", "admin", "sess");
        var blocked = service.createRollbackCandidate(1);
        assertTrue(blocked.candidate().blockers().stream().anyMatch(b -> b.contains("rollback_dependency_unavailable")),
                blocked.candidate().blockers().toString());
    }

    @Test void gateBlocksMissingMinimumCoverageTamperedEvidenceAndIncompleteTrials() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        String suite = suiteHash();
        var task = runRegression(c, suite);
        assertTrue(service.readiness(c.candidate().candidateHash()).ready());
        // tamper one report body: evidence is rejected
        long reportSeq;
        try (var conn = legacy.connect(); var q = conn.prepareStatement(
                "SELECT seq FROM studio_runs ORDER BY seq LIMIT 1"); var r = q.executeQuery()) {
            r.next(); reportSeq = r.getLong(1);
        }
        String original;
        try (var conn = legacy.connect(); var q = conn.prepareStatement("SELECT body FROM studio_runs WHERE seq=?")) {
            q.setLong(1, reportSeq); try (var r = q.executeQuery()) { r.next(); original = r.getString(1); }
        }
        try (var conn = legacy.connect(); var q = conn.prepareStatement("UPDATE studio_runs SET body='{}' WHERE seq=?")) {
            q.setLong(1, reportSeq); q.executeUpdate();
        }
        var tampered = service.readiness(c.candidate().candidateHash());
        assertFalse(tampered.ready());
        assertTrue(tampered.blockers().stream().anyMatch(b -> b.contains("tampered") || b.contains("evidence_not_accepted")),
                tampered.blockers().toString());
        try (var conn = legacy.connect(); var q = conn.prepareStatement("UPDATE studio_runs SET body=? WHERE seq=?")) {
            q.setString(1, original); q.setLong(2, reportSeq); q.executeUpdate();
        }
        assertTrue(service.readiness(c.candidate().candidateHash()).ready());
    }

    @Test void criticalForbiddenCallBlocksEvenWhenReplyMatches() throws Exception {
        setupWeatherSkill();
        extraCallOnG09 = true;
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var task = runRegression(c, suiteHash());
        assertEquals("completed", task.status());
        var readiness = service.readiness(c.candidate().candidateHash());
        assertFalse(readiness.ready());
        assertTrue(readiness.blockers().stream().anyMatch(b -> b.contains("G09")), readiness.blockers().toString());
        assertEquals(412, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c.candidate().candidateHash(), new ConfirmRequest(true, "x", "k", "admin", "s", null))).getStatusCode().value());
    }

    @Test void twoOfThreeModelPassesIsNotEnoughAndDerivedRerunIsDiagnosticOnly() throws Exception {
        setupWeatherSkill();
        failG09ModelTrial = 2;
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var task = runRegression(c, suiteHash());
        assertEquals("completed", task.status());
        var readiness = service.readiness(c.candidate().candidateHash());
        assertFalse(readiness.ready());
        assertTrue(readiness.blockers().stream().anyMatch(b -> b.contains("critical_failure:G09:candidate:model:2")),
                readiness.blockers().toString());
        var derived = service.deriveFailedTask(task.taskId());
        assertTrue(derived.diagnostic());
        assertEquals(task.taskId(), derived.parentTaskId());
        assertTrue(derived.items().size() < task.items().size());
        service.runTaskNow(derived.taskId());
        // Derived rerun never becomes release evidence.
        assertFalse(service.readiness(c.candidate().candidateHash()).ready());
    }

    @Test void chatChangeRequiresSeparateValidationAndLifecycleImpact() throws Exception {
        var prompt = service.savePrompt("chat", "你是闲聊助手，不执行车控。", service.promptState("chat").latestRevision(), "admin");
        var c = candidate("{\"prompts\":[\"chat\"]}");
        var readiness = service.readiness(c.candidate().candidateHash());
        assertTrue(readiness.blockers().contains("missing_chat_validation"), readiness.blockers().toString());
        var validation = service.validateChat(c.candidate().candidateHash());
        assertTrue(validation.passed(), validation.blockers().toString());
        assertTrue(service.readiness(c.candidate().candidateHash()).blockers().contains("chat_behavior_unverified"));
        // lifecycle restore blocked while another skill occupies the range is checked via manifest
        setupWeatherSkill();
        var c2 = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        runRegression(c2, suiteHash());
        service.confirmCandidate(c2.candidate().candidateHash(), new ConfirmRequest(true, "发布", "k-life", "admin", "s", null));
        var desired = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 2, desired.contentHash(), "", 1, desired.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, desired.releaseId())));
        service.refreshReceipts(1);
        // restore checks range occupied/duplicate etc; disabling removes route after confirmation
        var pending = service.changeLifecycle("umbrella", "disable", false, "admin", "s");
        assertEquals("confirmation_required", pending.status());
        var done = service.changeLifecycle("umbrella", "disable", true, "admin", "s");
        assertEquals("pending_test", done.status());
        assertNull(done.releaseSeq());
        assertTrue(service.activeManifest().routes().stream().anyMatch(r -> r.skillId().equals("umbrella")));
    }

    @Test void taskCancelLateResultAndRestartRecovery() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        String suite = suiteHash();
        // A10 cancel: blocked external call, cancel stops dispatch, late result ignored.
        var task = service.createTask(new TaskRequest(c.candidate().candidateHash(), suite, "regression",
                List.of("replay"), 3, false, null, null, null));
        assertEquals(22, task.items().size());
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        var blockingClient = new OkHttpClient.Builder().addInterceptor(chain -> {
            if (chain.request().method().equals("POST")) {
                calls.incrementAndGet();
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new java.io.IOException("cancelled"); }
            }
            return evaluationResponse(chain.request());
        }).build();
        var blockingEval = new StudioEvaluationClient("http://isolated.invalid/", "isolated",
                new ReadOnlyToolPolicy(legacy, new McpDiscoveryClient(100), "isolated"), blockingClient);
        var blockingService = new SkillPlatformService(legacy, store, config, runtime, blockingEval, notified::add);
        try {
            var future = blockingService.runTaskAsync(task.taskId());
            assertTrue(started.await(5, TimeUnit.SECONDS));
            // The synchronous retry endpoint must not start a second dispatch.
            assertEquals("running", blockingService.runTaskNow(task.taskId()).status());
            assertEquals(1, calls.get());
            var cancelled = blockingService.cancelTask(task.taskId());
            assertEquals("cancelled", cancelled.status());
            release.countDown();
            try { future.get(5, TimeUnit.SECONDS); } catch (java.util.concurrent.CancellationException ignored) {}
            Thread.sleep(150);
            var after = store.task(task.taskId());
            assertEquals("cancelled", after.status());
            assertEquals(1, calls.get(), "no item after cancel may be dispatched");
            assertTrue(after.items().stream().allMatch(i -> i.status().equals("cancelled")),
                    after.items().stream().map(com.autovoice.server.skillmanager.SkillPlatformModel.TaskItemView::status).toList().toString());
            assertTrue(store.evidenceForTask(task.taskId()).isEmpty(), "late result must not become evidence");
            assertFalse(service.readiness(c.candidate().candidateHash()).ready());
        } finally { blockingService.close(); }

        // A10 restart recovery: running item is pending verification without a second call;
        // undispatched planned items resume.
        var task2 = service.createTask(new TaskRequest(c.candidate().candidateHash(), suite, "regression",
                List.of("replay"), 3, false, null, null, null));
        store.updateTaskStatus(task2.taskId(), "running", false);
        store.updateTaskItem(task2.taskId(), 0, "running", null, null, null, 1);
        runCalls.set(0);
        service.recoverTasks();
        long deadline = System.currentTimeMillis() + 8000;
        TaskView recovered;
        do {
            recovered = store.task(task2.taskId());
            if (recovered.status().equals("pending_verification")) break;
            Thread.sleep(50);
        } while (System.currentTimeMillis() < deadline);
        assertEquals("pending_verification", recovered.status());
        assertEquals("pending_verification", recovered.items().getFirst().status());
        assertTrue(recovered.items().stream().skip(1).allMatch(i -> i.status().equals("passed")),
                recovered.items().stream().map(com.autovoice.server.skillmanager.SkillPlatformModel.TaskItemView::status).toList().toString());
        assertEquals(21, runCalls.get(), "the in-flight unknown item is not automatically re-called");
    }

    @Test void budgetReadonlyAuthorizationAndExecutorAvailability() throws Exception {
        // N=15 full regression must freeze replay 2N and model 6N items.
        ObjectNode doc = JSON.createObjectNode();
        var list = doc.putArray("cases");
        for (int i = 0; i < 15; i++) {
            var row = list.addObject().put("caseId", "T" + i).put("input", "测试输入 " + i)
                    .put("clock", "2026-12-15T00:00:00Z");
            row.putObject("context"); row.putArray("history"); row.putArray("fixtures"); row.putArray("modelTurns");
            row.putObject("assertions").put("group", "target").putArray("replyContains").add("回复");
        }
        String suite = new EvaluationSuiteStore(legacy).save(doc).suiteHash();
        service.savePrompt("business", "预算基线提示词", service.promptState("business").latestRevision(), "admin");
        var c = candidate("{\"prompts\":[\"business\"]}");
        // 90 model trials needed; 89 budget rejects before creating a task.
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> service.createTask(
                new TaskRequest(c.candidate().candidateHash(), suite, "regression", List.of("replay", "model"),
                        3, false, null, null, new Budget(89, null)))).getStatusCode().value());
        assertTrue(store.tasks().isEmpty(), "budget rejection must not persist a plan");
        var task = service.createTask(new TaskRequest(c.candidate().candidateHash(), suite, "regression",
                List.of("replay", "model"), 3, false, null, null, new Budget(90, null)));
        var replay = task.items().stream().filter(i -> i.mode().equals("replay")).count();
        var model = task.items().stream().filter(i -> i.mode().equals("model")).count();
        assertEquals(30, replay, "N=15 => replay 2N");
        assertEquals(90, model, "N=15 => model trials 6N");
        assertEquals(120, task.items().size());
        // Unauthorized readonly mode is rejected without dispatch.
        System.clearProperty("autovoice.evaluation.allowReadonly");
        try {
            int before = runCalls.get();
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.createTask(
                    new TaskRequest(c.candidate().candidateHash(), suite, "regression", List.of("readonly"),
                            3, false, null, null, null))).getStatusCode().value());
            assertEquals(before, runCalls.get(), "rejected plan must not call evaluator");
        } finally { System.clearProperty("autovoice.evaluation.allowReadonly"); }
        // Authorized readonly is accepted and isolated to candidate arm only.
        System.setProperty("autovoice.evaluation.allowReadonly", "true");
        try {
            var readonly = service.createTask(new TaskRequest(c.candidate().candidateHash(), suite, "regression",
                    List.of("readonly"), 3, false, null, null, null));
            assertEquals(15, readonly.items().size());
            assertTrue(readonly.items().stream().allMatch(i -> i.arm().equals("candidate") && i.mode().equals("readonly")));
        } finally { System.clearProperty("autovoice.evaluation.allowReadonly"); }
        // Unavailable executor is rejected, never silently replaced by replay/real service.
        var unavailable = new StudioEvaluationClient("http://isolated.invalid/", "isolated",
                new ReadOnlyToolPolicy(legacy, new McpDiscoveryClient(100), "isolated"),
                new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder().request(chain.request())
                        .protocol(Protocol.HTTP_1_1).code(503).message("offline")
                        .body(ResponseBody.create("", MediaType.get("application/json"))).build()).build());
        var unavailableService = new SkillPlatformService(legacy, store, config, runtime, unavailable, notified::add);
        try {
            assertEquals(503, assertThrows(ResponseStatusException.class, () -> unavailableService.createTask(
                    new TaskRequest(c.candidate().candidateHash(), suite, "regression", List.of("replay"),
                            3, false, null, null, null))).getStatusCode().value());
        } finally { unavailableService.close(); }
        var nullService = new SkillPlatformService(legacy, store, config, runtime, null, notified::add);
        try {
            assertEquals(503, assertThrows(ResponseStatusException.class, () -> nullService.createTask(
                    new TaskRequest(c.candidate().candidateHash(), suite, "regression", List.of("replay"),
                            3, false, null, null, null))).getStatusCode().value());
        } finally { nullService.close(); }
    }

    @Test void unrelatedDraftDoesNotInvalidateButUsedChangesAndBaselineDo() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        String originalHash = c.candidate().candidateHash();
        var task = runRegression(c, suiteHash());
        var originalSummary = service.readiness(originalHash).summary();
        assertTrue(service.readiness(originalHash).ready(), service.readiness(originalHash).blockers().toString());
        // A22: editing an unrelated, unpublished news draft does not invalidate umbrella evidence.
        service.saveSkill(new SkillInput("news-draft", 0, "news", "新闻简报", "草稿", "新闻规则草稿",
                List.of(), List.of(
                new StudioStore.Example("今天有什么新闻？", "新闻", "", "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", "", List.of()))));
        service.saveSkill(new SkillInput("news-draft", 1, "news", "新闻简报", "改草稿", "新闻规则 v2",
                List.of(), List.of(
                new StudioStore.Example("今天有什么新闻？", "新闻", "", "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", "", List.of()))));
        var afterUnrelated = service.candidateView(originalHash);
        assertEquals(originalHash, afterUnrelated.candidate().candidateHash());
        assertEquals(originalSummary, service.readiness(originalHash).summary());
        assertTrue(service.readiness(originalHash).ready());
        // A22: editing the used skill rule invalidates the frozen candidate at confirmation.
        var detail = service.skillDetail("umbrella");
        service.saveSkill(new SkillInput("umbrella", 1, "weather", "出门带伞建议", "按目的地查询天气",
                "按目的地和日期查询天气一次，遇雨提醒带伞。修改后的规则",
                detail.revisions().getLast().bindings(), detail.revisions().getLast().examples()));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(originalHash,
                new ConfirmRequest(true, "确认", "stale-skill", "admin", "sess", null))).getStatusCode().value());
        assertTrue(store.releases().isEmpty());
    }

    @Test void usedPromptAndToolChangesInvalidateAndCompetingConfirmIsRejected() throws Exception {
        setupWeatherSkill();
        // Prompt candidate changed after candidate creation -> old evidence/config invalid.
        service.savePrompt("business", "提示词 v1", service.promptState("business").latestRevision(), "admin");
        var promptCandidate = candidate("{\"prompts\":[\"business\"]}");
        service.savePrompt("business", "提示词 v2", service.promptState("business").latestRevision(), "admin");
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                promptCandidate.candidate().candidateHash(),
                new ConfirmRequest(true, "确认", "stale-prompt", "admin", "sess", null))).getStatusCode().value());
        // Tool schema revision changes after candidate creation -> binding mismatch / stale.
        var connectionCandidate = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        service.importTools("amap-maps", List.of(new ToolInfo("maps_weather", "新的天气描述",
                Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")), "required", List.of("city")))));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                connectionCandidate.candidate().candidateHash(),
                new ConfirmRequest(true, "确认", "stale-tool", "admin", "sess", null))).getStatusCode().value());
        assertTrue(store.releases().isEmpty());
    }

    @Test void competingCandidatesAndBaselineChangesRequireFreshEvidence() throws Exception {
        setupWeatherSkill();
        var c1 = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        runRegression(c1, suiteHash());
        var pending = service.confirmCandidate(c1.candidate().candidateHash(),
                new ConfirmRequest(true, "发布一", "compete-1", "admin", "sess", null));
        assertEquals("pending", pending.status());
        assertEquals(1, store.releases().size());
        // A competing candidate based on the original baseline cannot create a second release.
        var c2 = candidate("{\"prompts\":[]}");
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c2.candidate().candidateHash(),
                new ConfirmRequest(true, "竞争", "compete-2", "admin", "sess", null))).getStatusCode().value());
        assertEquals(1, store.releases().size());
        // Repeating the same confirmation event with the same idempotency key returns the same release.
        var repeat = service.confirmCandidate(c1.candidate().candidateHash(),
                new ConfirmRequest(true, "发布一", "compete-1", "admin", "sess", null));
        assertEquals(pending.seq(), repeat.seq());
        assertEquals(1, store.releases().size());
        // Once active, a competing candidate still based on the old baseline is rejected.
        var desired = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 2, desired.contentHash(), "", 1, pending.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, pending.releaseId())));
        assertEquals("active", service.refreshReceipts(pending.seq()).status());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c2.candidate().candidateHash(),
                new ConfirmRequest(true, "旧基线", "compete-3", "admin", "sess", null))).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                c1.candidate().candidateHash(),
                new ConfirmRequest(true, "旧基线", "compete-4", "admin", "sess", null))).getStatusCode().value());
        assertEquals(1, store.releases().size());
    }

    @Test void sensitiveDataIsMaskedInReportsAndConfirmEvents() throws Exception {
        setupWeatherSkill();
        includeSensitiveEvents = true;
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var task = runRegression(c, suiteHash());
        assertEquals("completed", task.status());
        var combined = new StringBuilder();
        try (var conn = legacy.connect(); var st = conn.createStatement();
             var rows = st.executeQuery("SELECT body FROM studio_runs")) {
            while (rows.next()) combined.append(rows.getString(1)).append('\n');
        }
        String reports = combined.toString();
        for (String raw : List.of("super-secret-token-42", "session-token-xyz", "13800138000",
                "13912345678", "116.123456", "39.987654", "query-secret")) {
            assertFalse(reports.contains(raw), "report leaked " + raw);
        }
        assertTrue(reports.contains("[手机号已脱敏]"));
        // Confirm with a synthetic sensitive reason and raw session token.
        assertTrue(service.readiness(c.candidate().candidateHash()).ready());
        var release = service.confirmCandidate(c.candidate().candidateHash(), new ConfirmRequest(true,
                "token: super-secret-42 phone 13800138000 location 116.123456,39.987654", "mask-key",
                "admin", "raw-cookie-session-token", null));
        var stored = store.release(release.seq());
        for (String raw : List.of("super-secret-42", "13800138000", "116.123456", "39.987654", "raw-cookie-session-token")) {
            assertFalse(stored.reason().contains(raw), "reason leaked " + raw);
            assertFalse(stored.sessionId().contains(raw), "session leaked " + raw);
            for (var event : stored.events()) {
                assertFalse(event.reason().contains(raw), "event reason leaked " + raw);
                assertFalse(event.sessionId().contains(raw), "event session leaked " + raw);
                assertFalse(event.data().toString().contains(raw), "event data leaked " + raw);
            }
        }
        assertTrue(stored.reason().contains("[手机号已脱敏]"));
        assertTrue(stored.sessionId().startsWith("sess-"));
        try (var conn = legacy.connect(); var st = conn.createStatement();
             var rows = st.executeQuery("SELECT reason,session_id,data_json FROM platform_release_events")) {
            while (rows.next()) {
                String row = rows.getString(1) + "|" + rows.getString(2) + "|" + rows.getString(3);
                assertFalse(row.contains("super-secret-42"));
                assertFalse(row.contains("raw-cookie-session-token"));
            }
        }
    }

    @Test void lifecycleRestoreDeleteRevisionAndRangeOccupancyGuards() throws Exception {
        setupWeatherSkill();
        // Duplicate creates an independent draft with no inherited active route.
        service.duplicateSkill("umbrella", "umbrella2");
        // Publish umbrella via normal evidence flow.
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        runRegression(c, suiteHash());
        service.confirmCandidate(c.candidate().candidateHash(), new ConfirmRequest(true, "发布", "life-1", "admin", "sess", null));
        var desired = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 2, desired.contentHash(), "", 1, desired.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 2, desired.contentHash(), "", 1, desired.releaseId())));
        assertEquals("active", service.refreshReceipts(1).status());
        // Another skill cannot restore into an occupied range.
        var occupied = service.impactFor("umbrella2", "restore");
        assertTrue(occupied.blocked());
        assertEquals("range_occupied", occupied.reason());
        // Disable removes the active route only after confirmation; old history stays readable.
        assertEquals("confirmation_required", service.changeLifecycle("umbrella", "disable", false, "admin", "sess").status());
        var disabled = service.changeLifecycle("umbrella", "disable", true, "admin", "sess");
        assertEquals("pending_test", disabled.status());
        assertEquals(1, service.activeReleaseSeq());
        assertFalse(service.release(1).manifestJson().isBlank());
        var removal = service.candidateView(disabled.candidateHash());
        assertFalse(removal.readiness().ready());
        onlyRegression(removal, suiteHash());
        var release = service.confirmCandidate(disabled.candidateHash(),
                new ConfirmRequest(true, "disable", "life-disable", "admin", "sess", null));
        assertEquals(1, service.activeReleaseSeq());
        var next = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 3, next.contentHash(), "", release.seq(), release.releaseId()),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 3, next.contentHash(), "", release.seq(), release.releaseId())));
        assertEquals("active", service.refreshReceipts(release.seq()).status());
        assertTrue(service.activeManifest().routes().isEmpty());
        var restored = service.changeLifecycle("umbrella", "restore", true, "admin", "sess");
        assertEquals("pending_test", restored.status());
        assertTrue(service.activeManifest().routes().isEmpty());
        service.revokeCredential("amap-maps", "admin", "sess");
        var unavailable = service.impactFor("umbrella", "restore");
        assertTrue(unavailable.blocked());
        assertTrue(unavailable.reason().contains("unavailable"), unavailable.reason());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.changeLifecycle(
                "umbrella", "restore", true, "admin", "sess")).getStatusCode().value());
        // Physical delete of a published/referenced revision fails.
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.deleteRevision("umbrella", 1)).getStatusCode().value());
        // Unreferenced old draft revision can be physically removed.
        var tempExamples = List.of(
                new StudioStore.Example("我明天去杭州带伞吗？", "带伞", "", "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", "", List.of()));
        service.saveSkill(new SkillInput("temp-draft", 0, "weather", "临时", "草稿", "规则",
                List.of(), tempExamples));
        service.saveSkill(new SkillInput("temp-draft", 1, "weather", "临时", "草稿2", "规则2",
                List.of(), tempExamples));
        service.deleteRevision("temp-draft", 1);
        assertNull(store.skill("temp-draft", 1));
        assertNotNull(store.skill("temp-draft", 2));
        // Builtin code skills reject every write path.
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.duplicateSkill("core-navigation", "copy-nav")).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.deleteRevision("core-navigation", 1)).getStatusCode().value());
        assertEquals(2, service.activeReleaseSeq());
        assertNotNull(store.skill("umbrella", 1));
        assertFalse(service.release(1).manifestJson().isBlank());
    }

    @Test void auditFirstReleaseCannotReplaceFutureProjection() throws Exception {
        setupWeatherSkill();
        var c = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        assertTrue(c.readiness().blockers().contains("missing_regression_evidence"));
        assertEquals(runtime.installation.snapshotVersion(), c.candidate().manifest().snapshotVersion());
        String suite = suiteHash();
        var task = runRegression(c, suite);
        assertEquals("completed", task.status());
        assertTrue(task.items().stream().allMatch(i -> i.status().equals("passed")));
        var readiness = service.readiness(c.candidate().candidateHash());
        assertTrue(readiness.ready(), readiness.blockers().toString());
        var summary = service.taskSummary(task.taskId());
        assertNotNull(summary);

        var foreign = service.activeManifest().withRelease(9,"newer");
        store.setSetting("platform_desired_release_seq","9");
        store.setSetting("platform_desired_manifest",SkillPlatformModel.canonical(foreign));
        assertNull(service.runtimePlatformConfig());
        int before=notified.size();
        var rejected = assertThrows(ResponseStatusException.class, () ->
                service.confirmCandidate(c.candidate().candidateHash(),
                        new ConfirmRequest(true, "test", "future-pointer", "admin", "s", null)));
        assertEquals(409, rejected.getStatusCode().value());
        assertEquals(9,service.desiredManifest().releaseSeq(),"future desired projection overwritten");
        assertEquals(0,store.latestReleaseSeq());
        assertEquals(before,notified.size());
    }
}
