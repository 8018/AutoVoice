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

abstract class SkillPlatformReleaseFixture {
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
    String evaluatorBuild = BUILD;
    volatile boolean extraCallOnG09;
    volatile int failG09ModelTrial = -1;
    volatile boolean includeSensitiveEvents;
    final java.util.concurrent.atomic.AtomicInteger runCalls = new java.util.concurrent.atomic.AtomicInteger();
    static final String BUILD = "b".repeat(64);

    static class FakeRuntime extends RuntimeManifestClient {
        volatile RuntimeManifest installation;
        volatile Status status;
        FakeRuntime(SqliteSkillStore store) { super(store, "secret", Map.of()); }
        @Override public RuntimeManifest installation() {
            if (installation == null) throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "unavailable");
            return installation;
        }
        volatile Runnable beforeReturn = () -> {};
        @Override public Status status() {
            var snapshot = status;
            beforeReturn.run();
            return snapshot;
        }
        @Override public RuntimeManifest verified() { return installation; }
        volatile List<String> configuredInstances = List.of("gw-east", "gw-west");
        @Override public List<String> instanceIds() { return configuredInstances; }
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
                    .body(ResponseBody.create(JSON.writeValueAsBytes(Map.of("buildSha", evaluatorBuild)), MediaType.get("application/json"))).build();
        }
        assertEquals("/api/internal/evaluations/run", request.url().encodedPath());
        runCalls.incrementAndGet();
        var buffer = new okio.Buffer(); Objects.requireNonNull(request.body()).writeTo(buffer);
        var run = JSON.readTree(buffer.readUtf8());
        assertEquals(evaluatorBuild, run.at("/manifest/buildSha").asText());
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

    // Older fixtures predate evaluated releases. Model a reviewed import explicitly.
    static void migratedCommand(SkillPlatformStore store, RuntimeManifest manifest, String baseHash) {
        store.addReleaseEvent(manifest.releaseSeq(), "import_confirmed_v1", "admin", "", "",
                Map.of("releaseId", manifest.releaseId(), "contentHash", manifest.contentHash(), "baseHash", baseHash));
    }

    void setupWeatherSkill() {
        String tools = "[{\"name\":\"maps_weather\",\"enabled\":true,\"readOnly\":true,\"parallelSafe\":true}]";
        // #259 permitted inline query credentials. Keep exercising that historical shape without
        // making it possible to create new plaintext URLs through the platform command.
        var old = new ConnectionInput("amap-maps", 0, "高德地图", "天气与地点", "llm",
                "https://mcp.amap.com/mcp?key=test", "", "", tools, true, List.of());
        assertThrows(ResponseStatusException.class, () -> service.saveConnection(old));
        legacy.serializedTransaction(() -> store.appendConnectionRevision(new ConnectionRevision(old.id(), 1, old.name(),
                old.description(), old.scope(), old.mcpUrl(), "", "", tools, true, List.of(), false, "")));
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

    TaskView onlyRegression(CandidateView c, String suiteHash) {
        var task = service.createTask(new TaskRequest(c.candidate().candidateHash(), suiteHash, "regression",
                List.of("replay", "model"), 3, false, null, null, null));
        assertEquals(88, task.items().size());
        return service.runTaskNow(task.taskId());
    }
}
