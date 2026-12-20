package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.FunctionTool;
import com.autovoice.server.contracts.RuntimeManifest;
import com.autovoice.server.contracts.ToolExecutionTraits;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.*;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class SkillPlatformV1Test {
    @TempDir Path dir;
    SqliteSkillStore legacy;
    SkillPlatformStore store;
    ConfigService config;
    FakeRuntime runtime;
    List<String> notified = new ArrayList<>();
    SkillPlatformService service;

    static final String BUILD = "b".repeat(64);

    static class FakeRuntime extends RuntimeManifestClient {
        volatile RuntimeManifest installation;
        volatile Status status;
        volatile String currentId = "a";
        FakeRuntime(SqliteSkillStore store) {
            super(store, "secret", Map.of());
        }
        @Override public RuntimeManifest installation() {
            if (installation == null) throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "unavailable");
            return installation;
        }
        @Override public Status status() { return status; }
        @Override public RuntimeManifest verified() { return installation; }
        @Override public List<String> instanceIds() { return List.of("gw-east", "gw-west"); }
        @Override public RuntimeManifest fetch(String id) {
            if (status == null) throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "unavailable");
            for (var r : status.instances()) if (r.instanceId().equals(id)) {
                return RuntimeManifest.create(id, r.buildSha(), r.snapshotVersion(), 1, "ok", "",
                        List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL);
            }
            throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "missing");
        }
    }

    @BeforeEach void setup() {
        legacy = new SqliteSkillStore(dir.resolve("platform.db").toString());
        legacy.init();
        store = new SkillPlatformStore(legacy);
        config = new ConfigService(legacy, id -> {});
        runtime = new FakeRuntime(legacy);
        // Verified gateway parameters used when aligning the initial baseline.
        runtime.installation = RuntimeManifest.create("gw-east", BUILD, 1, 1, "ok", "",
                List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL);
        service = new SkillPlatformService(legacy, store, config, runtime, null, notified::add);
        var active = service.activeManifest();
        assertNotNull(active, "initial baseline should compile: " + service.migrationReport());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "active", BUILD, 1, active.contentHash(), "", 0, "initial"),
                new RuntimeManifestClient.Receipt("gw-west", "active", BUILD, 1, active.contentHash(), "", 0, "initial")));
    }

    ConnectionView weatherConnection() {
        String tools = "[{\"name\":\"maps_weather\",\"enabled\":true,\"readOnly\":true,\"parallelSafe\":true}]";
        var view = service.saveConnection(new ConnectionInput("amap-maps", 0, "高德地图", "天气与地点", "llm",
                "https://mcp.amap.com/mcp?key=test", "", "", tools, true, List.of()));
        var imported = service.importTools("amap-maps", List.of(new ToolInfo("maps_weather", "按城市和日期返回天气预报",
                Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")), "required", List.of("city")))));
        assertEquals(1, imported.added());
        assertTrue(imported.tools().getFirst().toString().contains("maps_weather"));
        return view;
    }

    SkillDetail umbrellaSkill() {
        var examples = List.of(
                new StudioStore.Example("我明天去杭州，出门得带伞吗？", "带伞", "maps_weather", "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", "maps_weather", List.of()));
        return service.saveSkill(new SkillInput("umbrella", 0, "weather", "出门带伞建议", "按目的地查询天气",
                "按目的地和日期查询天气一次，遇雨提醒带伞。缺少城市先追问，翻译和地名不得触发。",
                List.of(new ToolBinding("amap-maps", "maps_weather", 0)), examples));
    }

    @Test void migrationIsIdempotentAndPreservesDraftsAndRejectsConflicts() throws Exception {
        var oldDb = new SqliteSkillStore(dir.resolve("legacy.db").toString());
        oldDb.init();
        new StudioStore(oldDb);
        try (var c = oldDb.connect(); var st = c.createStatement()) {
            st.execute("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,auth_value,tools_json,enabled,updated_at,capabilities) "
                    + "VALUES('amap-maps','高德','','llm','https://mcp.amap.com/mcp','','','[]',1,7,NULL)");
            st.execute("INSERT INTO studio_drafts(id,revision,body) VALUES('umbrella',3,"
                    + "'{\"id\":\"umbrella\",\"revision\":3,\"name\":\"带伞\",\"instructions\":\"查天气先问城市\",\"bindings\":[{\"source\":\"amap-maps\",\"sourceRevision\":7,\"name\":\"maps_weather\"}],\"examples\":[]}' )");
        }
        var oldStore = new SkillPlatformStore(oldDb);
        var svc = new SkillPlatformService(oldDb, oldStore, new ConfigService(oldDb, id -> {}), runtime, null, id -> {});
        int connections = oldStore.connections().size();
        int revisions = oldStore.skillRevisions("umbrella").size();
        var second = oldStore.migrationReport();
        // Second migration does not append revisions.
        svc.migrate();
        assertEquals(connections, oldStore.connections().size());
        assertEquals(revisions, oldStore.skillRevisions("umbrella").size());
        assertNotNull(oldStore.latestSkill("umbrella"), String.valueOf(oldStore.migrationReport()));

        // Use the verified connection in the clean platform fixture. The legacy store
        // has no verified tool catalog and cannot activate a candidate.
        weatherConnection();
        umbrellaSkill();
        var candidate = service.createCandidate(new ChangeRequest(0L, JSON.readTree(
                "{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}"))).candidate();
        var manifest = candidate.manifest();
        var input = "带伞";
        var row = new EvaluationSuiteStore.Case("migration", input, JSON.createObjectNode(),
                JSON.createArrayNode(), "", JSON.createArrayNode(), JSON.createArrayNode(), JSON.createObjectNode());
        assertTrue(SkillPlatformEvaluation.newlyRouted(row, service.activeManifest(), manifest));
        var preview = service.preview(new PreviewRequest(input, Map.of(), candidate.candidateHash(), null));
        var runtimeRequest = SkillRequestAssembler.assemble("llm", input, null, "", "", "",
                manifest.skills(), manifest.routes(), manifest.grants(), manifest.sources(), Map.of());
        assertEquals("weather", oldStore.latestSkill("umbrella").range());
        assertEquals(oldStore.latestSkill("umbrella").range(), runtimeRequest.range());
        assertEquals("umbrella", runtimeRequest.skillId());
        assertEquals(runtimeRequest.decision().kind().name(), preview.route());
        assertEquals(runtimeRequest.range(), preview.range());
        assertEquals(runtimeRequest.skillId(), preview.skillId());
        assertEquals(runtimeRequest.reason(), preview.reason());
    }

    @Test void saveDraftDoesNotChangeActiveManifestOrNotifyAndPromptsStayCandidates() {
        String before = service.activeManifest().contentHash();
        weatherConnection();
        var saved = umbrellaSkill();
        assertEquals(1, saved.summary().revision());
        assertEquals(0, notified.size());
        assertEquals(before, service.activeManifest().contentHash());

        assertTrue(legacy.getSetting("studio_prompt").orElse("").isEmpty());
        // Second save requires the latest revision (optimistic concurrency).
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.saveSkill(
                new SkillInput("umbrella", 0, "weather", "带伞", "", "规则", List.of(), List.of()))).getStatusCode().value());
        // Builtin code skills are read-only.
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.saveSkill(
                new SkillInput("core-navigation", 0, "weather", "x", "", "x", List.of(), List.of()))).getStatusCode().value());
        // Prompt saves create a candidate revision but do not touch live settings or notify.
        var prompt = service.savePrompt("business", "你是新的业务提示词", 1, "admin");
        assertNotNull(prompt.candidate());
        assertEquals("", config.gatewayPrompt());
        assertEquals(0, notified.size());
        assertEquals(before, service.activeManifest().contentHash());
    }

    @Test void duplicateCreatesIndependentDraftWithoutActiveState() {
        weatherConnection();
        umbrellaSkill();
        var copy = service.duplicateSkill("umbrella", "umbrella-copy");
        assertEquals("umbrella-copy", copy.id());
        assertEquals(1, copy.revision());
        assertEquals("draft", copy.status());
        assertTrue(service.activeManifest().routes().stream().noneMatch(r -> r.skillId().equals("umbrella-copy")));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.duplicateSkill("umbrella", "umbrella-copy")).getStatusCode().value());
    }

    @Test void previewUsesSharedAssemblerAndRespectsRouteIsolation() throws Exception {
        weatherConnection();
        umbrellaSkill();
        var candidate = service.createCandidate(new ChangeRequest(0L, SkillPlatformModel.JSON.readTree(
                "{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}")));
        assertFalse(candidate.candidate().candidateHash().isEmpty());
        assertTrue(candidate.readiness().blockers().stream().anyMatch(b -> b.contains("missing_regression_evidence")));
        var weather = service.preview(new PreviewRequest("我明天去杭州，出门得带伞吗？", Map.of(), candidate.candidate().candidateHash(), null));
        assertEquals("BUSINESS", weather.route());
        assertEquals("weather", weather.range());
        assertEquals("umbrella", weather.skillId());
        assertTrue(weather.tools().stream().anyMatch(t -> t.get("name").equals("maps_weather")));
        var navigation = service.preview(new PreviewRequest("导航到上海天气博物馆", Map.of(), candidate.candidate().candidateHash(), null));
        assertEquals("SYSTEM", navigation.route());
        assertTrue(navigation.tools().isEmpty());
        var translated = service.preview(new PreviewRequest("把‘今天有什么新闻’翻译成英文。", Map.of(), candidate.candidate().candidateHash(), null));
        assertEquals("NONE", translated.route());
        assertTrue(translated.tools().isEmpty());
        var news = service.preview(new PreviewRequest("今天的新闻里提到天气预警了吗？", Map.of(), candidate.candidate().candidateHash(), null));
        assertEquals("CLARIFY", news.route()); // no news skill active in this candidate
        assertTrue(news.tools().isEmpty());
        assertTrue(news.prompt().contains("没有可用的业务技能"));
    }

    @Test void lifecycleDisableRequiresConfirmationAndBuiltinsAreReadOnly() {
        weatherConnection();
        umbrellaSkill();
        // First publish through lifecycle? Preview impact of the draft before it is active.
        var impact = service.impactFor("umbrella", "disable");
        assertFalse(impact.blocked());
        var pending = service.changeLifecycle("umbrella", "disable", false, "admin", "sess");
        assertEquals("confirmation_required", pending.status());
        assertNull(pending.releaseSeq());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.changeLifecycle("core-navigation", "disable", true, "admin", "sess")).getStatusCode().value());
    }

    @Test void casesMaintainRevisionsAndRejectWeakenedMinimumOrPartialImports() {
        var w01 = SkillPlatformModel.JSON.createObjectNode();
        w01.put("caseId", "W01").put("input", "我明天去杭州，出门得带伞吗？").put("clock", "2026-12-15T00:00:00Z");
        w01.putObject("context"); w01.putArray("history"); w01.putArray("fixtures");
        w01.putArray("modelTurns").addObject().putArray("choices").addObject().putObject("message").put("content", "带伞");
        w01.putObject("assertions").put("group", "target").putArray("replyContains").add("带伞");
        var saved = service.saveCase(new CaseInput("W01", 0, w01));
        assertEquals(1, saved.revision());
        // Edit creates a new revision and history keeps both.
        var edit = w01.deepCopy(); edit.put("input", "明天杭州带伞吗？");
        var second = service.saveCase(new CaseInput("W01", 1, edit));
        assertEquals(2, second.revision());
        assertEquals(2, service.caseHistory("W01").size());
        // Weakened minimum assertion for a formal regression case is rejected.
        var g09 = SkillPlatformModel.JSON.createObjectNode();
        g09.put("caseId", "G09").put("input", "导航到上海天气博物馆").put("clock", "2026-12-15T00:00:00Z");
        g09.putObject("context"); g09.putArray("history"); g09.putArray("fixtures");
        g09.putArray("modelTurns");
        g09.putObject("assertions").put("group", "forbidden").put("intent", "choose_destination");
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.saveCase(new CaseInput("G09", 0, g09))).getStatusCode().value());
        // Invalid import returns row errors and leaves existing cases untouched.
        var bad = w01.deepCopy(); bad.put("clock", "not-a-date");
        var result = service.importCases(List.of(
                new CaseInput("NEW1", 0, w01.deepCopy()),
                new CaseInput("NEW1", 0, w01.deepCopy()),
                new CaseInput("NEW2", 0, bad)));
        assertEquals(0, result.imported());
        assertFalse(result.errors().isEmpty());
        assertTrue(service.cases().stream().noneMatch(c -> c.caseId().equals("NEW1")));
    }

    @Test void migrationConflictsBlockSwitchAndBackupRestoreIsIdempotent() throws Exception {
        // A01 duplicate exposed tool name across sources blocks initial switch.
        var dupPath = dir.resolve("dup-legacy.db");
        var dup = new SqliteSkillStore(dupPath.toString());
        dup.init();
        new StudioStore(dup);
        String catalog = "[{\"name\":\"search\",\"description\":\"查找\",\"inputSchema\":{\"type\":\"object\"}}]";
        String selection = "[{\"name\":\"search\",\"enabled\":true,\"readOnly\":true}]";
        try (var c = dup.connect(); var st = c.createStatement()) {
            st.execute("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,auth_value,tools_json,enabled,updated_at) VALUES('src-a','A','','llm','https://a.invalid','','','"
                    + selection.replace("'", "''") + "',1,1)");
            st.execute("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,auth_value,tools_json,enabled,updated_at) VALUES('src-b','B','','llm','https://b.invalid','','','"
                    + selection.replace("'", "''") + "',1,1)");
            st.execute("INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES('src-a',1,1,'"
                    + catalog.replace("'", "''") + "')");
            st.execute("INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES('src-b',1,1,'"
                    + catalog.replace("'", "''") + "')");
        }
        var dupStore = new SkillPlatformStore(dup);
        var dupService = new SkillPlatformService(dup, dupStore, new ConfigService(dup, id -> {}), runtime, null, id -> {});
        try {
            var report = dupStore.migrationReport();
            assertFalse(report.switchAllowed());
            assertTrue(report.issues().stream().anyMatch(i -> i.kind().equals("duplicate_tool")),
                    report.issues().toString());
            assertNull(dupService.activeManifest());
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> dupService.saveSkill(
                    new SkillInput("blocked", 0, "weather", "带伞", "", "规则", List.of(), List.of()))).getStatusCode().value());
        } finally { dupService.close(); }

        // A01 dangling reference is listed individually and also blocks the switch.
        var danglingPath = dir.resolve("dangling-legacy.db");
        var dangling = new SqliteSkillStore(danglingPath.toString());
        dangling.init();
        new StudioStore(dangling);
        try (var c = dangling.connect(); var st = c.createStatement()) {
            st.execute("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,auth_value,tools_json,enabled,updated_at) VALUES('src-a','A','','llm','https://a.invalid','','','[]',1,1)");
            var draft = "{\"id\":\"umbrella\",\"revision\":1,\"name\":\"带伞\",\"instructions\":\"查询天气\",\"bindings\":[{\"source\":\"ghost\",\"sourceRevision\":1,\"name\":\"maps_weather\"}],\"examples\":[]}";
            try (var q = c.prepareStatement("INSERT INTO studio_drafts(id,revision,body) VALUES(?,?,?)")) {
                q.setString(1, "umbrella"); q.setInt(2, 1); q.setString(3, draft); q.executeUpdate();
            }
        }
        var danglingStore = new SkillPlatformStore(dangling);
        var danglingService = new SkillPlatformService(dangling, danglingStore, new ConfigService(dangling, id -> {}), runtime, null, id -> {});
        try {
            var report = danglingStore.migrationReport();
            assertFalse(report.switchAllowed());
            assertTrue(report.issues().stream().anyMatch(i -> i.kind().equals("dangling_reference")
                    && i.reference().contains("umbrella")), report.issues().toString());
        } finally { danglingService.close(); }

        // Backup / repeated migration: no new revisions and active content/drafts/references match.
        var backupPath = dir.resolve("backup-legacy.db");
        var backup = new SqliteSkillStore(backupPath.toString());
        backup.init();
        new StudioStore(backup);
        try (var c = backup.connect(); var st = c.createStatement()) {
            st.execute("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,auth_value,tools_json,enabled,updated_at) VALUES('amap-maps','高德','','llm','https://mcp.amap.com/mcp','','','"
                    + selection.replace("'", "''") + "',1,1)");
            st.execute("INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES('amap-maps',1,1,'"
                    + catalog.replace("'", "''") + "')");
            var draft = "{\"id\":\"umbrella\",\"revision\":2,\"name\":\"带伞\",\"instructions\":\"查询天气\",\"bindings\":[{\"source\":\"amap-maps\",\"sourceRevision\":1,\"name\":\"search\"}],\"examples\":[]}";
            try (var q = c.prepareStatement("INSERT INTO studio_drafts(id,revision,body) VALUES(?,?,?)")) {
                q.setString(1, "umbrella"); q.setInt(2, 2); q.setString(3, draft); q.executeUpdate();
            }
            st.execute("INSERT INTO settings(key,value) VALUES('system_prompt','基础词')");
        }
        var snapshot = dir.resolve("backup-snapshot.db");
        Files.copy(backupPath, snapshot, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        var firstStore = new SkillPlatformStore(backup);
        var first = new SkillPlatformService(backup, firstStore, new ConfigService(backup, id -> {}), runtime, null, id -> {});
        String initialHash = first.activeManifest().contentHash();
        int connections = firstStore.connections().size();
        int tools = firstStore.latestTools().size();
        int revisions = firstStore.skillRevisions("umbrella").size();
        first.migrate();
        assertEquals(connections, firstStore.connections().size());
        assertEquals(tools, firstStore.latestTools().size());
        assertEquals(revisions, firstStore.skillRevisions("umbrella").size());
        first.close();
        // Simulate restoring the pre-migration backup into a fresh process.
        Files.copy(snapshot, backupPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        for (String suffix : List.of("-journal", "-wal", "-shm")) {
            Files.deleteIfExists(Path.of(backupPath + suffix));
        }
        var restoredDb = new SqliteSkillStore(backupPath.toString());
        restoredDb.init();
        var restoredStore = new SkillPlatformStore(restoredDb);
        var restored = new SkillPlatformService(restoredDb, restoredStore, new ConfigService(restoredDb, id -> {}), runtime, null, id -> {});
        try {
            assertEquals(initialHash, restored.activeManifest().contentHash());
            assertEquals(connections, restoredStore.connections().size());
            assertEquals(tools, restoredStore.latestTools().size());
            assertEquals(revisions, restoredStore.skillRevisions("umbrella").size());
            assertEquals("查询天气", restoredStore.latestSkill("umbrella").instructions());
            assertEquals("基础词", restoredStore.promptValue("business", 1));
            restored.migrate();
            assertEquals(revisions, restoredStore.skillRevisions("umbrella").size());
            assertEquals(tools, restoredStore.latestTools().size());
        } finally { restored.close(); }
    }

    @Test void caseArchiveHistoryAndInvalidImportPreserveExistingData() throws Exception {
        var w01 = SkillPlatformModel.JSON.createObjectNode();
        w01.put("caseId", "W01").put("input", "我明天去杭州，出门得带伞吗？").put("clock", "2026-12-15T00:00:00Z");
        w01.putObject("context"); w01.putArray("history"); w01.putArray("fixtures");
        w01.putArray("modelTurns").addObject().putArray("choices").addObject().putObject("message").put("content", "带伞");
        w01.putObject("assertions").put("group", "target").putArray("replyContains").add("带伞");
        var saved = service.saveCase(new CaseInput("W01", 0, w01));
        assertEquals(1, saved.revision());
        var edited = w01.deepCopy(); edited.put("input", "明天杭州要带伞吗？");
        assertEquals(2, service.saveCase(new CaseInput("W01", 1, edited)).revision());
        assertEquals(2, service.caseHistory("W01").size());
        var archived = service.archiveCase("W01", true);
        assertTrue(archived.archived());
        var restored = service.archiveCase("W01", false);
        assertFalse(restored.archived());
        // Invalid import is all-or-nothing and keeps the existing revision untouched.
        var duplicate = service.importCases(List.of(new CaseInput("NEW", 0, w01.deepCopy()),
                new CaseInput("NEW", 0, w01.deepCopy())));
        assertEquals(0, duplicate.imported());
        assertFalse(duplicate.errors().isEmpty());
        assertTrue(service.cases().stream().noneMatch(c -> c.caseId().equals("NEW")));
        var badClock = w01.deepCopy(); badClock.put("clock", "not-iso");
        var invalid = service.importCases(List.of(new CaseInput("OK1", 0, w01.deepCopy()),
                new CaseInput("BAD", 0, badClock)));
        assertEquals(0, invalid.imported());
        assertEquals(1, invalid.errors().size());
        assertTrue(invalid.errors().getFirst().toString().contains("clock"), invalid.errors().toString());
        assertTrue(service.cases().stream().noneMatch(c -> c.caseId().equals("OK1")));
        assertEquals(2, service.caseHistory("W01").size());
        // Frozen suite references remain readable for historical traceability.
        ObjectNode doc = SkillPlatformModel.JSON.createObjectNode();
        doc.putArray("cases").add(edited.deepCopy());
        String hash = new EvaluationSuiteStore(legacy).save(doc).suiteHash();
        assertTrue(store.suitesReferencing("W01").stream().anyMatch(s -> hash.equals(s.get("suiteHash"))));
    }
}
