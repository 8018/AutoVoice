package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.PlatformConfig;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.DirectToolInjector;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.skillmcp.RuntimeReceipt;
import com.autovoice.server.skillmcp.SkillConfig;
import com.autovoice.server.skillmcp.SkillPlatformClient;
import com.autovoice.server.skillmcp.SystemPromptStore;
import com.autovoice.server.skillmcp.SkillRequestAssembler;
import com.autovoice.server.skillmcp.SkillRoutingPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class SkillPlatformV1Test {
    @Test void allReceiptEntrypointsRejectBadBaseline() {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, "wrong", "confirmed");
        store.setSetting("platform_desired_manifest", canonical(car));
        store.setSetting("platform_desired_release_seq","1");
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        assertThrows(ResponseStatusException.class, () -> service.refreshReceipts(1));
        assertThrows(ResponseStatusException.class, () -> service.release(1));
        assertThrows(ResponseStatusException.class, service::releases);
        assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
        assertEquals(0, service.activeReleaseSeq());
        assertEquals("confirmed", store.release(1).status());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"foreignId", "failedId", "seq", "hash", "build",
            "unknown", "unverified", "unreachable", "duplicate", "missing", "unexpected", "noStatus"})
    void recoveryRejectsInconsistentEvidence(String defect) {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, base.contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active", service.refreshReceipts(1).status());
        var failed = base.withRelease(2, "disable");
        projectPending(failed, 1L, car.contentHash());
        var east = installed("gw-east", failed);
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(east, installed("gw-west", car)));
        assertEquals("partial", service.refreshReceipts(2).status());
        var identity = defect.equals("failedId") ? failed : car;
        var west = new RuntimeManifestClient.Receipt("gw-west", switch (defect) {
            case "unknown", "unverified", "unreachable" -> defect;
            default -> "pending";
        }, defect.equals("build") ? "other" : BUILD, 2,
                defect.equals("hash") ? "other" : identity.contentHash(), "release_sequence_changed",
                defect.equals("seq") ? 3 : identity.releaseSeq(),
                defect.endsWith("Id") ? "foreign" : identity.releaseId());
        runtime.status = defect.equals("noStatus") ? null : new RuntimeManifestClient.Status("partial", switch (defect) {
            case "duplicate" -> List.of(east, east);
            case "missing" -> List.of(east);
            case "unexpected" -> List.of(east, west, installed("gw-third", car));
            default -> List.of(east, west);
        });
        int notifications = notified.size();
        var before = store.release(2);
        var error = assertThrows(ResponseStatusException.class, () -> service.recoverRelease(2,
                new RecoverRequest(true, "check", "admin", "session")));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(notifications, notified.size());
        assertEquals(before, store.release(2));
        assertEquals(1, service.activeReleaseSeq());
        assertEquals(2, store.latestReleaseSeq());
    }

    @Test void activationRollsBackAndRetryRepairsLegacyPartialWrites() throws Exception {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, base.contentHash(), "pending");
        var projection = new ReleaseProjection(store, null, legacy, System::currentTimeMillis);
        assertThrows(IllegalStateException.class, () -> projection.activate(store.release(1), car));
        store.setSetting("platform_desired_manifest", canonical(car));
        store.setSetting("platform_desired_release_seq", "1");
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        try(var conn=legacy.connect(); var sql=conn.createStatement()) {
            sql.execute("CREATE TRIGGER fail_write BEFORE INSERT ON settings WHEN NEW.key='platform_active_manifest' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, () -> service.refreshReceipts(1));
            assertEquals("pending", store.release(1).status());
            assertEquals(0, service.activeReleaseSeq());
            assertEquals(base.contentHash(), service.activeManifest().contentHash());
            sql.execute("DROP TRIGGER fail_write");
        }
        assertEquals("active", service.retryRelease(1).status());
        assertEquals(1, service.activeManifest().releaseSeq());
        // Simulate a partial write left by a pre-transaction installation.
        store.setSetting("platform_active_manifest", canonical(base));
        store.setSetting("platform_active_release_seq", "0");
        assertEquals("active", service.retryRelease(1).status());
        assertEquals(1, service.activeReleaseSeq());
        assertEquals(car.contentHash(), service.activeManifest().contentHash());
        assertEquals(1, service.refreshReceipts(1).events().stream().filter(e -> e.type().equals("active")).count());
    }

    @Test void retryRepairsLegacyConfirmedBeforeNotifyAndOnlyOnce() throws Exception {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, base.contentHash(), "confirmed");
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", base), installed("gw-west", base)));
        int sent = notified.size();
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_repair BEFORE INSERT ON settings " +
                    "WHEN NEW.key='platform_desired_release_seq' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, () -> service.retryRelease(1));
            assertEquals(base, service.desiredManifest());
            assertEquals(sent, notified.size());
            sql.execute("DROP TRIGGER fail_repair");
        }
        service.retryRelease(1);
        assertEquals(car, service.desiredManifest());
        assertEquals(0, service.activeReleaseSeq());
        assertEquals(1, service.retryRelease(1).events().stream().filter(e -> e.type().equals("desired_repaired")).count());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active", service.retryRelease(1).status());
    }

    @Test void retryRejectsWrongBaselineEvenWithCompleteDesiredPointer() {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, "wrong", "confirmed");
        store.setSetting("platform_desired_manifest", canonical(car));
        store.setSetting("platform_desired_release_seq", "1");
        int sent = notified.size();
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        assertEquals(sent, notified.size());
        assertEquals(0, service.activeReleaseSeq());
    }

    @Test void retryRequiresMatchingReleaseIdentityForEveryReceipt() {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, service.activeManifest().contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car.withRelease(1, "other"))));
        assertEquals("partial", service.refreshReceipts(1).status());
        assertEquals(0, service.activeReleaseSeq());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active", service.retryRelease(1).status());
    }

    @Test void retryCannotOverwriteUnrelatedOrNewerRelease() {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, "wrong", "confirmed");
        int sent = notified.size();
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        recordRelease(car.withRelease(2, "next"), 1L, car.contentHash(), "pending");
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        assertEquals(sent, notified.size());
        assertEquals(0, service.desiredManifest().releaseSeq());
    }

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
                "https://mcp.amap.com/mcp", "query:key", "env:TEST_AMAP_KEY", tools, true, List.of()));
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

    private static final String WEATHER = "上海明天会下雨吗";
    private static final String DATE = "今天几号";
    private static final StudioStore.Binding MAPS = new StudioStore.Binding("amap-maps", 1, "maps_weather");
    private static final StudioStore.Binding CLOCK = new StudioStore.Binding("builtin-datetime", 1, "get_current_datetime");

    @Test void migrationWeatherControl() throws Exception {
        verifyMigration("umbrella", "按城市查询天气", List.of(MAPS), "weather", false);
    }

    @Test void migrationLiveWeatherControl() throws Exception {
        verifyMigration("umbrella", "按城市查询天气", List.of(MAPS), "weather", true);
    }

    @Test void migrationDateControl() throws Exception {
        verifyMigration("calendar", "查询日期", List.of(CLOCK), "datetime", true);
    }

    @Test void migrationMissingCatalog() throws Exception {
        verifyMigration("broken", "按城市查询天气", List.of(MAPS), "weather", true);
    }

    @Test void migrationWeatherWithDate() throws Exception {
        verifyMigration("umbrella", "按城市和日期查询天气", List.of(MAPS), "weather", true);
    }

    @Test void migrationDraftWeatherWithDate() throws Exception {
        verifyMigration("umbrella", "按城市和日期查询天气", List.of(MAPS), "weather", false);
    }

    @Test void migrationAmbiguousTools() throws Exception {
        verifyMigration("mixed", "查询日期和天气", List.of(CLOCK, MAPS), "", true);
    }

    @Test void migrationTextFallbackRequiresOneRangeAndPreservesBaseline() throws Exception {
        var active = service.activeManifest();
        try (var c = legacy.connect();
             var save = c.prepareStatement("INSERT INTO studio_drafts(id,revision,body) VALUES(?,1,?)")) {
            for (var draft : List.of(
                    new StudioStore.Draft("single", 1, "简报", "查询新闻", List.of(), List.of()),
                    new StudioStore.Draft("multiple", 1, "天气", "查询日期", List.of(), List.of()))) {
                save.setString(1, draft.id());
                save.setString(2, canonical(draft));
                save.executeUpdate();
            }
        }
        for (int i = 0; i < 2; i++) {
            assertTrue(service.migrate().switchAllowed());
            assertEquals("news", store.latestSkill("single").range());
            assertEquals("", store.latestSkill("multiple").range());
            assertEquals(active, service.activeManifest());
        }
    }

    @Test void migrationAmbiguousToolsReversed() throws Exception {
        verifyMigration("mixed", "查询日期和天气", List.of(MAPS, CLOCK), "", true);
    }

    @Test void migrationAmbiguousDraftOnlyBlocksCandidate() throws Exception {
        verifyMigration("mixed", "查询日期和天气", List.of(CLOCK, MAPS), "", false);
    }

    @Test void migrationExplicitChatOverridesMixedTools() throws Exception {
        verifyMigration("explicit", "查询日期和天气", List.of(CLOCK, MAPS), "chat", true, "chat");
    }

    private void verifyMigration(String id, String instructions, List<StudioStore.Binding> bindings,
                                 String expected, boolean live) throws Exception {
        verifyMigration(id, instructions, bindings, expected, live, "");
    }

    private void verifyMigration(String id, String instructions, List<StudioStore.Binding> bindings,
                                 String expected, boolean live, String explicit) throws Exception {
        var db = new SqliteSkillStore(dir.resolve(id + ".db").toString());
        db.init();
        new StudioStore(db);
        boolean broken = id.equals("broken");
        // A date-only question is an explicit negative example for the weather skill.
        var examples = new ArrayList<StudioStore.Example>();
        if (bindings.contains(MAPS)) examples.add(new StudioStore.Example(WEATHER, "天气", MAPS.name(), "", List.of()));
        examples.add(new StudioStore.Example(DATE, bindings.contains(CLOCK) ? "日期" : "",
                bindings.contains(CLOCK) ? CLOCK.name() : "", "maps_weather", List.of()));
        examples.add(new StudioStore.Example("导航到上海天气博物馆", "", "", bindings.getFirst().name(), List.of()));
        var draft = new StudioStore.Draft(id, 3, id, instructions, bindings, examples);
        try (var c = db.connect();
             var source = c.prepareStatement("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,"
                     + "auth_value,tools_json,enabled,updated_at) VALUES(?,?,'','llm',?,'','',?,1,1)");
             var catalog = c.prepareStatement("INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES(?,1,1,?)");
             var save = c.prepareStatement("INSERT INTO studio_drafts(id,revision,body) VALUES(?,3,?)")) {
            for (var binding : bindings) {
                source.setString(1, binding.source());
                source.setString(2, binding.source());
                source.setString(3, binding.equals(MAPS) ? "https://mcp.amap.com/mcp" : "http://127.0.0.1:8093/mcp/datetime");
                source.setString(4, canonical(List.of(Map.of("name", binding.name(), "enabled", true, "readOnly", true))));
                source.executeUpdate();
                if (broken) continue;
                catalog.setString(1, binding.source());
                catalog.setString(2, canonical(List.of(new ToolInfo(binding.name(), binding.name(), Map.of("type", "object")))));
                catalog.executeUpdate();
            }
            if ("chat".equals(explicit)) {
                try (var scope = c.createStatement()) {
                    scope.executeUpdate("UPDATE skills SET scope='chat'");
                }
            }
            save.setString(1, id);
            save.setString(2, canonical(draft));
            save.executeUpdate();
        }
        if (live) db.setSetting("studio_active", canonical(List.of(draft)));
        var migrated = new SkillPlatformStore(db);
        if (!explicit.isEmpty()) {
            migrated.insertSkillRevisionIfAbsent(new SkillRevision(id, 3, explicit, id, "", instructions,
                    bindings.stream().map(b -> new ToolBinding(b.source(), b.name(), 1)).toList(),
                    false, examples, ""));
        }
        var gateway = new FakeRuntime(db);
        gateway.installation = runtime.installation;
        try (var svc = new SkillPlatformService(db, migrated, new ConfigService(db, ignored -> {}),
                gateway, null, ignored -> {})) {
            var report = svc.migrationReport();
            var skill = migrated.latestSkill(id);
            var active = svc.activeManifest();
            var tools = migrated.latestTools();
            var connections = migrated.connections();
            System.out.printf("R03 %s live=%s report=%s skill=%s active=%s%n", id, live, report, skill,
                    active == null ? "-" : active.contentHash());
            assertEquals(3, skill.revision());
            assertEquals(examples, skill.examples());
            assertEquals(bindings.stream().map(b -> new ToolBinding(b.source(), b.name(), 1)).toList(), skill.bindings());
            assertEquals(bindings.size(), connections.size());
            assertEquals(broken ? 0 : bindings.size(), tools.size());
            for (var binding : skill.bindings()) {
                assertEquals(1, migrated.connection(binding.sourceId()).revision());
                if (!broken) {
                    var tool = migrated.tool(binding.sourceId(), binding.toolName(), 1);
                    assertEquals(1, tool.connectionRevision());
                    assertTrue(tool.readOnly());
                    assertEquals("active", tool.status());
                }
            }
            var repeated = svc.migrate();
            System.out.printf("R03 %s repeated=%s%n", id, repeated);
            assertEquals(report.issues(), repeated.issues());
            assertEquals(report.switchAllowed(), repeated.switchAllowed());
            assertEquals(report.initialManifestHash(), repeated.initialManifestHash());
            assertEquals(connections, migrated.connections());
            assertEquals(tools, migrated.latestTools());
            assertEquals(List.of(skill), migrated.skillRevisions(id));
            assertEquals(active, svc.activeManifest());
            var changes = JSON.createObjectNode();
            changes.putArray("skills").addObject().put("id", id).put("revision", 3);
            var request = new ChangeRequest(0L, changes);
            if (!report.switchAllowed()) {
                assertNull(active);
                assertFalse(report.issues().isEmpty());
                if (broken) assertEquals(List.of(new MigrationIssue("dangling_reference", "broken:amap-maps/maps_weather",
                        "draft references a missing source or tool revision")), report.issues());
                else {
                    assertTrue(live);
                    assertTrue(expected.isEmpty(), report.toString());
                    assertEquals("", skill.range());
                    assertEquals(List.of(new MigrationIssue("unmappable_active_skill", id,
                            "conflicting tool ranges: {get_current_datetime=datetime, maps_weather=weather}")),
                            report.issues());
                }
                var error = assertThrows(ResponseStatusException.class, () -> svc.createCandidate(request));
                System.out.printf("R03 %s %s%n", id, error.getMessage());
                assertEquals(409, error.getStatusCode().value());
                assertEquals("迁移存在未解决冲突，已暂停切换", error.getReason());
                assertNull(svc.activeManifest());
                return;
            }
            assertFalse(broken);
            assertTrue(report.issues().isEmpty());
            assertEquals(live ? 1 : 0, active.routes().size());
            if (!explicit.isEmpty()) {
                assertEquals(expected, skill.range());
                assertEquals(expected, active.routes().getFirst().range());
                return;
            }
            var candidate = svc.createCandidate(request).candidate();
            if (!live && expected.isEmpty()) {
                assertEquals("", skill.range());
                assertTrue(candidate.blockers().contains("unsupported_range:" + id + ":"), candidate.blockers().toString());
                assertTrue(candidate.manifest().routes().isEmpty());
                assertEquals(active, svc.activeManifest());
                return;
            }
            System.out.printf("R03 %s candidate=%s manifest=%s blockers=%s%n", id, candidate.candidateHash(),
                    candidate.manifest().contentHash(), candidate.blockers());
            if (live) assertEquals(active.contentHash(), candidate.manifest().contentHash());
            if (live) verifyRoutes(svc, skill, active, null);
            verifyRoutes(svc, skill, candidate.manifest(), candidate.candidateHash());
            for (var input : List.of(WEATHER, DATE, "那后天呢")) {
                var row = new EvaluationSuiteStore.Case(id, input, JSON.createObjectNode(),
                        JSON.createArrayNode(), "", JSON.createArrayNode(), JSON.createArrayNode(), JSON.createObjectNode());
                boolean added = SkillPlatformEvaluation.newlyRouted(row, active, candidate.manifest());
                System.out.printf("R03 %s input=%s newlyRouted=%s%n", id, input, added);
                assertEquals(!live && input.equals(skill.range().equals("weather") ? WEATHER : DATE), added);
            }
            assertTrue(candidate.blockers().isEmpty(), candidate.blockers().toString());
            assertFalse(expected.isEmpty(), "Ambiguous live skill switched without disambiguation");
            assertEquals(expected, skill.range());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"date", "weather", "mixedLive", "mixedDraft",
            "stale", "wrongVersion", "higher", "changedSource", "missing", "draftStale", "rollback", "examples",
            "unknown", "duplicate", "corrupt", "collision", "scope", "staleDraft", "sameNumber", "otherDraft", "mappedHigher"})
    void migrationSnapshot(String mode) throws Exception {
        String id = "station";
        var db = new SqliteSkillStore(dir.resolve("snapshot.db").toString());
        db.init();
        new StudioStore(db);
        var weather = mode.equals("higher") ? new StudioStore.Binding(MAPS.source(), 2, MAPS.name()) : MAPS;
        var live = switch (mode) {
            case "date", "draftStale", "staleDraft" -> List.of(CLOCK);
            case "mixedLive" -> List.of(CLOCK, MAPS);
            default -> List.of(weather);
        };
        var bindings = mode.equals("mixedDraft") ? List.of(CLOCK, MAPS) : List.of(weather);
        var examples = List.of(new StudioStore.Example(WEATHER, "天气", MAPS.name(), "", List.of()),
                new StudioStore.Example("导航到上海天气博物馆", "", "", MAPS.name(), List.of()));
        var draft = new StudioStore.Draft(id, 3, id, "查询天气草稿", bindings, examples);
        boolean date = live.contains(CLOCK);
        var first = new StudioStore.Draft(id, mode.equals("rollback") ? 8 : mode.equals("sameNumber") ? 3 : 1, id,
                date ? "查询日期" : "查询天气", live, List.of());
        if (mode.equals("examples")) first = new StudioStore.Draft(id, 3, id, draft.instructions(), bindings, List.of());
        try (var c = db.connect();
             var source = c.prepareStatement("INSERT INTO skills(id,name,description,scope,mcp_url,auth_header,"
                     + "auth_value,tools_json,enabled,updated_at) VALUES(?,?,'','llm',?,'','',?,1,1)");
             var catalog = c.prepareStatement("INSERT INTO studio_catalog(source,revision,configured_at,body) VALUES(?,1,1,?)");
             var save = c.prepareStatement("INSERT INTO studio_drafts(id,revision,body) VALUES(?,3,?)")) {
            for (var binding : List.of(MAPS, CLOCK)) {
                source.setString(1, binding.source());
                source.setString(2, binding.source());
                source.setString(3, binding.equals(MAPS) ? "https://mcp.amap.com/mcp" : "http://127.0.0.1:8093/mcp/datetime");
                source.setString(4, canonical(List.of(Map.of("name", binding.name(), "enabled", true, "readOnly", true))));
                source.executeUpdate();
                catalog.setString(1, binding.source());
                catalog.setString(2, canonical(List.of(new ToolInfo(binding.name(), binding.name(), Map.of("type", "object")))));
                catalog.executeUpdate();
            }
            save.setString(1, id);
            save.setString(2, canonical(draft));
            save.executeUpdate();
            if (mode.equals("otherDraft")) {
                save.setString(1, "other");
                save.setString(2, canonical(new StudioStore.Draft("other", 3, "other", "未发布",
                        List.of(new StudioStore.Binding("ghost", 41, "missing")), List.of())));
                save.executeUpdate();
            }
            try (var review = c.prepareStatement("INSERT INTO studio_reviews VALUES(?,1,'snap','live',?,1)")) {
                var history = new ArrayList<StudioStore.Draft>();
                if (!mode.equals("unknown")) history.add(first);
                if (mode.equals("rollback")) {
                    history.add(new StudioStore.Draft(id, 9, id, "另一版", bindings, List.of()));
                    history.add(first);
                }
                int seq = 0;
                for (var row : history) {
                    review.setInt(1, ++seq);
                    review.setString(2, canonical(List.of(row)));
                    review.executeUpdate();
                }
            }
            try (var st = c.createStatement()) {
                switch (mode) {
                    case "wrongVersion", "higher", "draftStale" ->
                            st.executeUpdate("UPDATE studio_catalog SET revision=2 WHERE source='amap-maps'");
                    case "stale", "staleDraft" -> st.executeUpdate("UPDATE skills SET updated_at=2 WHERE id='amap-maps'");
                    case "scope" -> st.executeUpdate("UPDATE skills SET scope='chat' WHERE id='amap-maps'");
                    case "missing" -> st.executeUpdate("DELETE FROM studio_catalog WHERE source='amap-maps'");
                    case "changedSource" -> {
                        st.executeUpdate("UPDATE studio_catalog SET source='other' WHERE source='amap-maps'");
                        st.executeUpdate("UPDATE skills SET id='other' WHERE id='amap-maps'");
                    }
                }
            }
        }
        db.setSetting("studio_active", mode.equals("corrupt") ? "{" :
                canonical(mode.equals("duplicate") ? List.of(first, first) : List.of(first)));
        var migrated = new SkillPlatformStore(db);
        if (mode.equals("staleDraft") || mode.equals("mappedHigher"))
            migrated.appendToolRevision(MAPS.source(), MAPS.name(), "previous", JSON.createObjectNode(),
                    true, false, false, false, 1, "active");
        if (mode.equals("collision")) migrated.insertSkillRevisionIfAbsent(new SkillRevision(id, 1, "weather",
                id, "", "异文", List.of(new ToolBinding(MAPS.source(), MAPS.name(), 1)), false, examples, ""));
        var gateway = new FakeRuntime(db);
        gateway.installation = runtime.installation;
        try (var svc = new SkillPlatformService(db, migrated, new ConfigService(db, ignored -> {}),
                gateway, null, ignored -> {})) {
            var report = svc.migrationReport();
            var active = svc.activeManifest();
            assertEquals(report.issues(), svc.migrate().issues());
            assertEquals(active, svc.activeManifest());
            String issue = switch (mode) {
                case "wrongVersion" -> "catalog_revision";
                case "stale" -> "stale_catalog";
                case "changedSource" -> "changed_source";
                case "missing" -> "dangling_reference";
                case "scope" -> "source_scope";
                case "duplicate" -> "duplicate_active_rule";
                case "mixedLive", "unknown", "collision", "corrupt" -> "unmappable_active_skill";
                default -> "";
            };
            if (!issue.isEmpty()) {
                assertFalse(report.switchAllowed());
                assertNull(active);
                assertTrue(report.issues().stream().anyMatch(i -> issue.equals(i.kind())), report.toString());
                return;
            }
            assertTrue(report.switchAllowed(), report.toString());
            int revision = mode.equals("examples") ? 3 : 1;
            var skill = migrated.skill(id, revision);
            var initial = svc.manifestForHash(report.initialManifestHash());
            assertEquals(initial.skills(), active.skills());
            assertEquals(initial.routes(), active.routes());
            assertEquals(initial.grants(), active.grants());
            assertEquals(initial.sources(), active.sources());
            assertEquals(BUILD, active.buildSha());
            assertEquals(1, active.skills().size());
            assertEquals(first.instructions(), active.skills().getFirst().instructions());
            if (mode.equals("staleDraft")) assertTrue(active.sources().stream().flatMap(source -> source.tools().stream())
                    .noneMatch(tool -> MAPS.name().equals(tool.name())));
            if (mode.equals("otherDraft")) {
                var other = migrated.latestSkill("other");
                assertEquals(41, other.bindings().getFirst().toolRevision());
                assertFalse(svc.compileTrial(other).blockers().isEmpty());
            }
            if (mode.equals("rollback")) {
                assertEquals("另一版", migrated.skill(id, 2).instructions());
                assertEquals(3, migrated.skillRevisions(id).size());
            }
            if (!mode.equals("examples")) assertTrue(skill.examples().isEmpty());
            assertEquals(date ? "datetime" : "weather", skill.range());
            assertEquals(List.of(new ToolBinding(live.getFirst().source(), live.getFirst().name(),
                    mode.equals("mappedHigher") ? 2 : 1)), skill.bindings());
            assertEquals(skill.bindings().stream().map(b -> new RuntimeManifest.SkillTool(
                    b.sourceId(), b.toolName(), b.toolRevision())).toList(), active.skills().getFirst().bindings());
            assertEquals(examples, migrated.latestSkill(id).examples());
            assertEquals(3, migrated.latestSkill(id).revision());
            var cfg = svc.runtimePlatformConfig();
            assertEquals(active.contentHash(), cfg.contentHash());
            assertEquals(active.skills(), cfg.skills());
            assertEquals(active.grants(), cfg.grants());
            assertEquals(active.routes(), cfg.routes());
            verifyRoutes(svc, skill, active, null);
            var changes = JSON.createObjectNode();
            changes.putArray("skills").addObject().put("id", id).put("revision", 3);
            var candidate = svc.createCandidate(new ChangeRequest(0L, changes)).candidate();
            if (mode.equals("mixedDraft")) {
                assertTrue(candidate.blockers().contains("unsupported_range:station:"));
            } else if (mode.equals("draftStale") || mode.equals("staleDraft")) {
                var blocker = (mode.equals("draftStale") ? "catalog_revision" : "stale_catalog")
                        + ":station:amap-maps/maps_weather";
                assertTrue(candidate.blockers().contains(blocker));
                assertTrue(svc.compileTrial(migrated.latestSkill(id)).blockers().contains(blocker));
                assertThrows(ResponseStatusException.class, () -> svc.changeLifecycle(id, "restore", true, "", ""));
                assertThrows(ResponseStatusException.class, () -> svc.duplicateSkill(id, "copy"));
                if (mode.equals("draftStale")) {
                    var selected = new ToolBinding(MAPS.source(), MAPS.name(), 1);
                    svc.saveSkill(new SkillInput(id, 3, "weather", id, "", draft.instructions(), List.of(selected), examples));
                    assertEquals(4, migrated.latestSkill(id).revision());
                    assertTrue(svc.compileTrial(migrated.latestSkill(id)).blockers().isEmpty());
                    assertTrue(svc.compileTrial(migrated.skill(id, 3)).blockers().contains(blocker));
                    assertEquals(active, svc.activeManifest());
                }
            } else {
                assertTrue(candidate.blockers().isEmpty(), candidate.blockers().toString());
                var row = new EvaluationSuiteStore.Case(id, WEATHER, JSON.createObjectNode(),
                        JSON.createArrayNode(), "", JSON.createArrayNode(), JSON.createArrayNode(), JSON.createObjectNode());
                assertEquals(date, SkillPlatformEvaluation.newlyRouted(row, active, candidate.manifest()));
            }
        }
    }

    private void verifyRoutes(SkillPlatformService svc, SkillRevision skill, RuntimeManifest manifest, String hash) {
        assertEquals(List.of(new RuntimeManifest.SkillRoute(skill.range(), skill.id(), skill.revision())), manifest.routes());
        var keys = skill.bindings().stream().map(ToolBinding::key).sorted().toList();
        var available = new LinkedHashMap<String, FunctionTool>();
        for (var source : manifest.sources()) for (var tool : source.tools())
            available.put(source.id() + "/" + tool.name(), tool);
        var primary = skill.range().equals("weather") ? WEATHER : DATE;
        record Probe(String input, String previous, String previousRange, boolean valid, String reason) {}
        for (var p : List.of(new Probe(primary, "c", skill.range(), false, "explicit_target"),
                new Probe(primary.equals(DATE) ? WEATHER : DATE, "c", skill.range(), false, "range_unavailable"),
                new Probe("那后天呢", "c", skill.range(), true, "follow_up"),
                new Probe("那后天呢", "other", skill.range(), true, "no_match"),
                new Probe("那后天呢", "c", skill.range(), false, "no_match"),
                new Probe("那后天呢", "c", "unknown", true, "no_match"),
                new Probe("查天气再播新闻", "c", skill.range(), true, "multiple_business_targets"),
                new Probe("今天有什么新闻？", "c", skill.range(), true, "range_unavailable"),
                new Probe("陪我聊会天", "c", skill.range(), true, "chat_request"),
                new Probe("导航到上海天气博物馆", "c", skill.range(), true, "navigation"))) {
            var ctx = new SkillRouter.Context("c", p.previous(), p.previousRange(), p.valid(), primary,
                    false, false, null, null, List.of(skill.range()));
            var policy = SkillRoutingPolicy.route(p.input(), ctx);
            var preview = svc.preview(new PreviewRequest(p.input(), Map.of("conversationId", "c",
                    "previousConversationId", p.previous(), "previousRange", p.previousRange(),
                    "contextValid", p.valid(), "previousInput", primary), hash, null));
            var actual = SkillRequestAssembler.assemble("llm", p.input(), ctx, "", "", "",
                    manifest.skills(), manifest.routes(), manifest.grants(), manifest.sources(), available);
            System.out.printf("R03 %s %s %s decision=%s keys=%s%n", skill.id(), hash == null ? "active" : "candidate",
                    p, actual.decision(), actual.allowedKeys());
            assertEquals(policy.kind(), actual.decision().kind());
            assertEquals(policy.range(), actual.decision().range());
            assertEquals(policy.reason(), actual.reason());
            assertEquals(policy.candidates(), actual.decision().candidates());
            if (p.reason().equals("multiple_business_targets"))
                assertEquals(List.of("weather", "news"), actual.decision().candidates());
            assertEquals(p.reason(), actual.reason());
            assertEquals(actual.reason(), preview.reason());
            assertEquals(actual.range(), preview.range());
            assertEquals(actual.decision().kind().name(), preview.route());
            assertEquals(actual.skillId(), preview.skillId());
            boolean selected = p.reason().equals("explicit_target") || p.reason().equals("follow_up");
            if (selected) assertEquals(skill.range(), actual.range());
            assertEquals(selected ? skill.id() : "", actual.skillId());
            assertEquals(selected ? keys : List.of(), actual.allowedKeys());
            assertEquals(actual.allowedKeys(), preview.allowedTools());
            assertEquals(actual.allowedKeys().stream().map(available::get).toList(), actual.tools());
            assertEquals(actual.tools().stream().map(FunctionTool::name).toList(),
                    preview.tools().stream().map(tool -> tool.get("name")).toList());
        }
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

        // A dangling draft blocks only its own candidate.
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
            assertTrue(report.switchAllowed());
            var changes = JSON.createObjectNode();
            changes.putArray("skills").addObject().put("id", "umbrella");
            var candidate = danglingService.createCandidate(new ChangeRequest(0L, changes)).candidate();
            assertTrue(candidate.blockers().contains("dangling_reference:umbrella:ghost/maps_weather"));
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

    @Test void customRangeSkillValidatesRoutingCompilesAndPreviewsEndToEnd() {
        weatherConnection();
        var amapTool = store.toolsForConnection("amap-maps").stream()
                .filter(t -> t.name().equals("maps_weather")).findFirst().orElseThrow();
        var binding = List.of(new ToolBinding("amap-maps", "maps_weather", amapTool.revision()));
        var examples = List.of(
                new StudioStore.Example("西湖边有什么好吃的？", "推荐", "maps_weather", "", List.of()),
                new StudioStore.Example("把“西湖边有什么好吃的”翻译成英文", "", "", "maps_weather", List.of()));

        // 1. Custom range without routing keywords is blocked at compile time.
        service.saveSkill(new SkillInput("poi-missing-kw", 0, "poi_qa", "周边美食", "", "推荐周边美食",
                binding, examples, null));
        var missingChanges = JSON.createObjectNode();
        missingChanges.putArray("connections").add("amap-maps");
        missingChanges.putArray("skills").addObject().put("id", "poi-missing-kw").put("revision", 1);
        var missingCandidate = service.createCandidate(new ChangeRequest(0L, missingChanges)).candidate();
        assertTrue(missingCandidate.blockers().contains("missing_routing_keywords:poi-missing-kw"),
                missingCandidate.blockers().toString());

        // 2. Single-character keyword and system-shadowed keyword are blocked.
        service.saveSkill(new SkillInput("poi-bad-kw", 0, "poi_qa", "周边美食", "", "推荐周边美食",
                binding, examples, new SkillRouter.RoutingSpec(List.of("吃"), List.of(), true)));
        var badChanges = JSON.createObjectNode();
        badChanges.putArray("connections").add("amap-maps");
        badChanges.putArray("skills").addObject().put("id", "poi-bad-kw").put("revision", 1);
        var badCandidate = service.createCandidate(new ChangeRequest(0L, badChanges)).candidate();
        assertTrue(badCandidate.blockers().contains("invalid_routing_spec:poi-bad-kw"),
                badCandidate.blockers().toString());

        service.saveSkill(new SkillInput("poi-sys-kw", 0, "poi_qa", "周边美食", "", "推荐周边美食",
                binding, examples, new SkillRouter.RoutingSpec(List.of("结束对话"), List.of(), true)));
        var sysChanges = JSON.createObjectNode();
        sysChanges.putArray("connections").add("amap-maps");
        sysChanges.putArray("skills").addObject().put("id", "poi-sys-kw").put("revision", 1);
        var sysCandidate = service.createCandidate(new ChangeRequest(0L, sysChanges)).candidate();
        assertTrue(sysCandidate.blockers().stream().anyMatch(b -> b.startsWith("routing_shadowed_by_system:poi-sys-kw")),
                sysCandidate.blockers().toString());

        // 3. Valid custom range with declarative routing compiles cleanly, previews, and triggers newlyRouted.
        var routing = new SkillRouter.RoutingSpec(List.of("有什么好吃的", "推荐美食"), List.of("做法"), true);
        service.saveSkill(new SkillInput("poi-ok", 0, "poi_qa", "周边美食问答", "高德周边问答", "用简短口语推荐周边美食",
                binding, examples, routing));
        assertTrue(service.workspace().supportedRanges().contains("poi_qa"));
        var okChanges = JSON.createObjectNode();
        okChanges.putArray("connections").add("amap-maps");
        okChanges.putArray("skills").addObject().put("id", "poi-ok").put("revision", 1);
        var okCandidate = service.createCandidate(new ChangeRequest(0L, okChanges)).candidate();
        assertTrue(okCandidate.blockers().isEmpty(), okCandidate.blockers().toString());
        assertTrue(okCandidate.manifest().intact());

        var previewHit = service.preview(new PreviewRequest("西湖边有什么好吃的？", Map.of(), okCandidate.candidateHash(), null));
        assertEquals("BUSINESS", previewHit.route());
        assertEquals("poi_qa", previewHit.range());
        assertEquals("poi-ok", previewHit.skillId());
        assertEquals(List.of("amap-maps/maps_weather"), previewHit.allowedTools());

        var previewExcluded = service.preview(new PreviewRequest("推荐美食做法教程", Map.of(), okCandidate.candidateHash(), null));
        assertEquals("NONE", previewExcluded.route());

        var row = new EvaluationSuiteStore.Case("P01", "西湖边有什么好吃的？", JSON.createObjectNode(),
                JSON.createArrayNode(), "2026-12-15T00:00:00Z", JSON.createArrayNode(),
                JSON.createArrayNode(), JSON.createObjectNode());
        assertTrue(SkillPlatformEvaluation.newlyRouted(row, service.activeManifest(), okCandidate.manifest()));
    }

    @Test void configurableCarControlSkillBindsDeviceActionCatalogAndReplacesReadOnlyPlaceholder() {
        // core-car-control read-only placeholder is gone; builtin-vehicle/car_control is in the tool catalog.
        assertTrue(service.workspace().skills().stream().noneMatch(s -> "core-car-control".equals(s.get("id"))));
        assertTrue(service.toolViews().stream().anyMatch(t -> "builtin-vehicle".equals(t.connectionId())
                && "car_control".equals(t.name()) && t.approvedOperation() && !t.readOnly()));
        assertTrue(service.connections().stream().anyMatch(c -> "builtin-vehicle".equals(c.id())));

        var candidate = vehicleCandidate();
        assertTrue(candidate.manifest().sources().stream().anyMatch(s -> "builtin-vehicle".equals(s.id())
                && "device_action".equals(s.effectiveKind())));

        var winPreview = service.preview(new PreviewRequest("打开车窗", Map.of(), candidate.candidateHash(), null));
        assertEquals("BUSINESS", winPreview.route());
        assertEquals("car_control", winPreview.range());
        assertEquals("car-control", winPreview.skillId());
        assertEquals(List.of("builtin-vehicle/car_control"), winPreview.allowedTools());
        var acPreview = service.preview(new PreviewRequest("空调温度调到24度", Map.of(), candidate.candidateHash(), null));
        assertEquals("SYSTEM", acPreview.route());
    }

    private Candidate vehicleCandidate() {
        var routing = new SkillRouter.RoutingSpec(List.of("车窗", "开窗", "关窗", "摇下"), List.of("空调", "温度"), false);
        var binding = List.of(new ToolBinding("builtin-vehicle", "car_control", 1));
        var examples = List.of(
                new StudioStore.Example("打开车窗", "车窗", "car_control", "", List.of()),
                new StudioStore.Example("把“打开车窗”翻译成英文", "", "", "car_control", List.of()));
        service.saveSkill(new SkillInput("car-control", 0, "car_control", "车控（车窗）", "可配置车窗技能",
                "仅当用户明确要求打开或关闭车窗时调用 car_control，否定句禁止调用。", binding, examples, routing));

        var changes = JSON.createObjectNode();
        changes.putArray("connections").add("builtin-vehicle");
        changes.putArray("skills").addObject().put("id", "car-control").put("action", "update");
        var candidate = service.createCandidate(new ChangeRequest(0L, changes)).candidate();
        assertTrue(candidate.blockers().isEmpty(), candidate.blockers().toString());
        assertTrue(candidate.manifest().intact());
        var trial = service.compileTrial(store.latestSkill("car-control"));
        assertTrue(trial.blockers().isEmpty(), trial.blockers().toString());
        assertEquals(candidate.manifest().contentHash(), trial.manifest().contentHash());
        return candidate;
    }

    @Test void externalConnectionCannotShadowBuiltInVehicle() {
        var error = assertThrows(ResponseStatusException.class, () -> service.saveConnection(new ConnectionInput(
                "builtin-vehicle", 0, "外部工具", "", "llm", "https://example.test/mcp", "", "", "[]", true, List.of())));
        assertEquals(400, error.getStatusCode().value());
        assertNull(store.connection("builtin-vehicle"));
    }

    @Test void weatherCannotBindVehicleEvenThroughLegacyDraft() {
        var refs = List.of(new ToolBinding("builtin-vehicle", "car_control", 1));
        assertThrows(ResponseStatusException.class, () -> service.saveSkill(new SkillInput(
                "unsafe", 0, "weather", "天气", "", "查天气", refs, List.of())));
        store.insertSkillRevisionIfAbsent(new SkillRevision("unsafe", 1, "weather", "天气", "",
                "查天气", refs, false, List.of(), "llm"));
        var trial = service.compileTrial(store.latestSkill("unsafe"));
        assertTrue(trial.blockers().contains("unapproved_tool:unsafe:builtin-vehicle/car_control"));
        assertTrue(trial.manifest().grants().stream().flatMap(g -> g.tools().stream()).findAny().isEmpty());
    }

    private void recordRelease(RuntimeManifest manifest, Long parent, String baseHash, String status) {
        store.createRelease(manifest.releaseId(), parent, baseHash, manifest.contentHash(), manifest.contentHash(),
                canonical(manifest), status, null, "test", "admin", "session", null, null, runtime.instanceIds());
        SkillPlatformReleaseFixture.migratedCommand(store, manifest, baseHash);
    }

    private void projectPending(RuntimeManifest manifest, Long parent, String baseHash) {
        recordRelease(manifest, parent, baseHash, "pending");
        store.setSetting("platform_desired_manifest", canonical(manifest));
        store.setSetting("platform_desired_release_seq", Long.toString(manifest.releaseSeq()));
    }

    private RuntimeManifestClient.Receipt installed(String instance, RuntimeManifest manifest) {
        return new RuntimeManifestClient.Receipt(instance, "active", BUILD, manifest.releaseSeq() + 1,
                manifest.contentHash(), "", manifest.releaseSeq(), manifest.releaseId());
    }

    @Test void publishedVehicleCandidateRoundTripsThroughGatewayReceipt() throws Exception {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, service.activeManifest().contentHash(), "pending");
        store.setSetting("platform_desired_manifest", canonical(car));
        assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
        store.setSetting("platform_desired_release_seq", "1");
        var wire = JSON.writeValueAsBytes(service.runtimePlatformConfig());
        var config = JSON.readValue(wire, PlatformConfig.class);
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(); }
            @Override public PlatformConfig fetchPlatformConfig() { return config; }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (c,t) -> fail("unexpected MCP connection"),
                List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)))) {
            registry.refresh();
            var receipt = RuntimeReceipt.from(registry.runtimeState(), "gw-east", BUILD,
                    car.searchProvider(), car.policy(), car.model());
            assertEquals("ok", receipt.lastRefreshStatus());
            assertEquals(car.sources(), receipt.sources());
            assertEquals(car.contentHash(), receipt.contentHash());
            assertEquals(car.releaseId(), receipt.releaseId());
        }
    }

    @Test void vehicleRollbackAndRecoveryUseCodeCatalogWithoutConnectionRows() throws Exception {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, base.contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active", service.refreshReceipts(1).status());
        var failed = base.withRelease(2, "disable");
        projectPending(failed, 1L, car.contentHash());
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(
                installed("gw-east", failed), installed("gw-west", car)));
        assertEquals("partial", service.refreshReceipts(2).status());
        var before = service.desiredManifest();
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_recovery BEFORE INSERT ON settings " +
                    "WHEN NEW.key='platform_release_prompt_3_chat' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, () -> service.recoverRelease(2,
                    new RecoverRequest(true, "恢复车窗", "admin", "session")));
            assertEquals(2, store.latestReleaseSeq());
            assertEquals(before, service.desiredManifest());
            sql.execute("DROP TRIGGER fail_recovery");
        }
        var recovery = service.recoverRelease(2, new RecoverRequest(true, "恢复车窗", "admin", "session"));
        assertEquals("recovering", recovery.status());
        store.setSetting("platform_desired_manifest", canonical(failed));
        store.setSetting("platform_desired_release_seq", "2");
        service.retryRelease(3);
        assertEquals(3, service.desiredManifest().releaseSeq());
        var restored = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("partial", List.of(
                installed("gw-east", restored), installed("gw-west", restored)));
        var stillRecovering = service.refreshReceipts(3);
        assertEquals("recovering", stillRecovering.status());
        assertTrue(stillRecovering.liveHealth().anomalies().contains("runtime_status:partial"));
        assertEquals(stillRecovering.events(), service.refreshReceipts(3).events());
        assertEquals(car.contentHash(), restored.contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", restored), installed("gw-west", restored)));
        assertEquals("active", service.refreshReceipts(3).status());
        var rollback = service.createRollbackCandidate(1).candidate();
        assertTrue(rollback.blockers().isEmpty(), rollback.blockers().toString());
        assertEquals(car.contentHash(), rollback.manifest().contentHash());
    }

    @Test void rollbackRejectsUnavailableVehicleToolRevision() {
        var car = vehicleCandidate().manifest();
        var refs = List.of(new RuntimeManifest.SkillTool("builtin-vehicle", "car_control", 2));
        var skill = new RuntimeManifest.Skill("car-control", 1, "car_control", "车窗", "控制车窗", refs, false);
        var incompatible = RuntimeManifest.create("manager", BUILD, 1, 1, "ok", "", "", car.sources(),
                List.of(), List.of(skill), car.routes(), List.of(new RuntimeManifest.SkillGrant(skill.id(), skill.range(), refs)),
                car.capabilities(), car.bindings(), car.searchProvider(), car.policy(), car.model(), 1, "old");
        recordRelease(incompatible, null, service.activeManifest().contentHash(), "active");
        // The historical row is not the current active projection.
        var current = service.activeManifest().withRelease(2, "current");
        recordRelease(current, 1L, incompatible.contentHash(), "active");
        store.setSetting("platform_active_manifest", canonical(current));
        store.setSetting("platform_active_release_seq", "2");
        store.setSetting("platform_active_release_id", "current");
        ReleaseEvidence.promptProjection(new PlatformManifests(store, runtime), current).forEach(store::setSetting);
        store.setSetting("platform_desired_manifest", canonical(current));
        store.setSetting("platform_desired_release_seq", "2");
        // The current release needs independent activation evidence, unlike the incompatible rollback target.
        for (var id : runtime.instanceIds()) store.saveTarget(2, ReleaseTransitions.observe(
                id, current, installed(id, current), 100));
        store.addReleaseEvent(2L, "active", "", "", "",
                Map.of("releaseId", current.releaseId(), "contentHash", current.contentHash()));
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", current), installed("gw-west", current)));
        var blockers = service.createRollbackCandidate(1).candidate().blockers();
        assertTrue(blockers.contains("rollback_tool_revision_unavailable:car-control:builtin-vehicle/car_control"),
                blockers.toString());
    }
    private RuntimeManifest activateVehicleRelease() {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, base.contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active",service.refreshReceipts(1).status());
        return car;
    }
    @Test void activeFeedCannotServeDetachedContent() {
        var initial=service.activeManifest();
        var car=activateVehicleRelease();
        store.setSetting("platform_desired_manifest", canonical(initial.withRelease(1,"windows")));
        var feed=service.runtimePlatformConfig();
        assertTrue(feed==null || feed.contentHash().equals(car.contentHash()), "feed sent different content under the active ID and sequence");
    }
    @Test void freshRuntimeDriftIsVisible() {
        var car=activateVehicleRelease();
        var old=store.release(1);
        runtime.status=new RuntimeManifestClient.Status("partial",List.of(installed("gw-east",car),
                installed("gw-west", car.withRelease(1,"foreign"))));
        var view=service.refreshReceipts(1);
        assertEquals("active", view.status());
        assertEquals("partial", view.liveHealth().state());
        assertEquals("release_id_mismatch", view.liveHealth().targets().getLast().reason());
        assertEquals("partial", service.release(1).liveHealth().state());
        assertEquals("partial", service.releases().getFirst().liveHealth().state());
        assertEquals(old, store.release(1));
    }
    @Test void feedReadDoesNotExposeHistoricalReleaseAfterNewerActivation() {
        var initial=service.activeManifest();
        var car=activateVehicleRelease();
        var disable=initial.withRelease(2,"disable");
        projectPending(disable, 1L, car.contentHash());
        runtime.status=new RuntimeManifestClient.Status("active",List.of(installed("gw-east",disable),installed("gw-west",disable)));
        assertEquals("active",service.refreshReceipts(2).status());
        store.setSetting("platform_desired_manifest",canonical(car));
        var feed=service.runtimePlatformConfig();
        assertTrue(feed==null || feed.releaseSeq()==2, "feed served obsolete release despite sequence projection 2");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"broken", "null", "missing", "seq", "activeSeq",
            "activeId", "activeBody", "prompt", "ack", "deleted"})
    void activeFeedRejectsIncompleteOrDetachedProjections(String defect) throws Exception {
        var car = activateVehicleRelease();
        var current = service.runtimePlatformConfig();
        assertEquals(car.contentHash(), current.contentHash());
        switch (defect) {
            case "broken" -> store.setSetting("platform_desired_manifest", "{");
            case "null" -> store.setSetting("platform_desired_manifest", "null");
            case "missing" -> store.setSetting("platform_desired_manifest", "");
            case "seq" -> store.setSetting("platform_desired_release_seq", "0");
            case "activeSeq" -> store.setSetting("platform_active_release_seq", "bad");
            case "activeId" -> store.setSetting("platform_active_release_id", "foreign");
            case "activeBody" -> store.setSetting("platform_active_manifest", canonical(car.withRelease(1, "foreign")));
            case "prompt" -> store.setSetting("platform_prompts_by_manifest_" + car.contentHash(),
                    canonical(Map.of("business", "substituted")));
            case "ack", "deleted" -> {
                try (var db = legacy.connect(); var sql = db.createStatement()) {
                    if (defect.equals("deleted")) {
                        sql.executeUpdate("DELETE FROM platform_release_events");
                        sql.executeUpdate("DELETE FROM platform_release_targets");
                        sql.executeUpdate("DELETE FROM platform_releases");
                    } else sql.executeUpdate("UPDATE platform_release_targets SET ack_seq=0");
                }
            }
        }
        try {
            assertNull(service.runtimePlatformConfig());
        } catch (ResponseStatusException rejected) {
            assertEquals(409, rejected.getStatusCode().value());
        }
    }

    @Test void activeFeedReadsOnlyCommittedProjectionsDuringPublication() throws Exception {
        var car = activateVehicleRelease();
        var next = car.withRelease(2, "next");
        try (var workers = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            legacy.transaction(() -> {
                recordRelease(next, 1L, car.contentHash(), "pending");
                store.setSetting("platform_desired_manifest", canonical(next));
                try {
                    var old = workers.submit(service::runtimePlatformConfig).get(5, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(1, old.releaseSeq());
                    assertEquals(car.releaseId(), old.releaseId());
                } catch (Exception error) { throw new AssertionError(error); }
                store.setSetting("platform_desired_release_seq", "2");
                return null;
            });
        }
        var published = service.runtimePlatformConfig();
        assertEquals(2, published.releaseSeq());
        assertEquals(car.releaseId(), published.parentReleaseId());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"absent", "missing", "duplicate", "extra", "status"})
    void activeHealthDoesNotRewriteActivationOrDuplicateEvents(String defect) {
        var car = activateVehicleRelease();
        var old = store.release(1);
        var east = installed("gw-east", car);
        var west = installed("gw-west", car);
        runtime.status = defect.equals("absent") ? null : new RuntimeManifestClient.Status(
                defect.equals("status") ? "partial" : "active", switch (defect) {
                    case "missing" -> List.of(east);
                    case "duplicate" -> List.of(east, west, west, west);
                    case "extra" -> List.of(east, west, installed("unknown", car));
                    default -> List.of(east, west);
                });
        var live = service.refreshReceipts(1).liveHealth();
        assertEquals(defect.equals("absent") ? "unverified" : "partial", live.state());
        if (defect.equals("duplicate")) assertEquals("unverified", live.targets().getLast().state());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(east, west));
        assertEquals("active", service.refreshReceipts(1).liveHealth().state());
        assertEquals(old, store.release(1));
    }

    @Test void readingReleasesCannotDowngradeAfterLatestRowLoss() throws Exception {
        var initial=service.activeManifest();
        var car=activateVehicleRelease();
        var disable=initial.withRelease(2,"disable");
        projectPending(disable, 1L, car.contentHash());
        runtime.status=new RuntimeManifestClient.Status("active",List.of(installed("gw-east",disable),installed("gw-west",disable)));
        assertEquals("active",service.refreshReceipts(2).status());
        assertEquals(2,service.runtimePlatformConfig().releaseSeq());
        try(var db=legacy.connect();var sql=db.createStatement()){
            sql.executeUpdate("DELETE FROM platform_release_events WHERE release_seq=2");
            sql.executeUpdate("DELETE FROM platform_release_targets WHERE release_seq=2");
            sql.executeUpdate("DELETE FROM platform_releases WHERE seq=2");
        }
        assertNull(service.runtimePlatformConfig());
        var before = store.release(1);
        assertEquals("release_history_gap", service.releases().getFirst().liveHealth().feedBlocker());
        assertEquals("release_history_gap", service.release(1).liveHealth().feedBlocker());
        assertEquals("release_history_gap", service.refreshReceipts(1).liveHealth().feedBlocker());
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        assertEquals(2, service.activeReleaseSeq());
        assertEquals(disable, service.desiredManifest());
        assertEquals(before, store.release(1));
        var feed=service.runtimePlatformConfig();
        assertTrue(feed==null || feed.releaseSeq()>=2,()->"served seq="+feed.releaseSeq()+" after read");
    }
    @Test void ackLossStopsPublicationEvenWhenRuntimeHealthy() throws Exception {
        var car=activateVehicleRelease();
        try(var db=legacy.connect();var sql=db.createStatement()){
            sql.executeUpdate("UPDATE platform_release_targets SET ack_seq=0");
        }
        assertNull(service.runtimePlatformConfig());
        var view=service.release(1);
        assertEquals("active", view.liveHealth().state());
        assertEquals("ack_evidence_missing", view.liveHealth().feedBlocker());
        assertNull(service.runtimePlatformConfig());
        assertFalse(service.bookkeepingReleaseAllowed());
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
    }
    @Test void changingAnomaliesVisibleWhileStillPartial() {
        var car=vehicleCandidate().manifest().withRelease(1,"windows");
        projectPending(car, null, service.activeManifest().contentHash());
        runtime.status=new RuntimeManifestClient.Status("partial",List.of(installed("gw-east",car)));
        assertEquals("partial",service.refreshReceipts(1).status());
        runtime.status=new RuntimeManifestClient.Status("partial",List.of(installed("gw-east",car),
            installed("gw-west",car),installed("gw-foreign",car)));
        var view=service.refreshReceipts(1);
        assertEquals("partial",view.status());
        assertTrue(view.targets().stream().allMatch(t->"active".equals(t.state())));
        assertTrue(view.liveHealth().anomalies().contains("unexpected_instance:gw-foreign"));
        assertTrue(service.release(1).liveHealth().anomalies().contains("unexpected_instance:gw-foreign"));
        assertEquals(view.events(), service.refreshReceipts(1).events());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east",car), installed("gw-west",car)));
        var resolved = service.refreshReceipts(1);
        assertEquals("active", resolved.status());
        assertTrue(resolved.liveHealth().anomalies().isEmpty());
    }

    @Test void missingHistoricalTargetStopsFeed() throws Exception {
        var car=activateVehicleRelease();
        assertEquals(2,store.release(1).targets().size());
        try(var db=legacy.connect();var sql=db.createStatement()){
            assertEquals(1,sql.executeUpdate("DELETE FROM platform_release_targets WHERE instance_id='gw-west'"));
        }
        var view=service.release(1);
        assertTrue(view.liveHealth().anomalies().contains("membership_changed"));
        assertTrue(service.runtimePlatformConfig()==null,"feed served with half the original ACK rows missing");
    }

    @Test void pendingReadsNeverActivateOrWriteEvenWithAllReceipts() {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, service.activeManifest().contentHash(), "pending");
        store.setSetting("platform_desired_manifest", canonical(car));
        store.setSetting("platform_desired_release_seq", "1");
        var before = store.release(1);
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        assertEquals("active", service.release(1).liveHealth().state());
        assertEquals("pending", service.releases().getFirst().status());
        assertEquals(before, store.release(1));
        assertEquals(0, service.activeReleaseSeq());
        assertEquals("active", service.refreshReceipts(1).status());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"replace", "extra", "empty", "missingEvidence"})
    void retryCannotManufactureMissingMembership(String defect) throws Exception {
        activateVehicleRelease();
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.executeUpdate(switch (defect) {
                case "replace" -> "UPDATE platform_release_targets SET instance_id='foreign' WHERE instance_id='gw-east'";
                case "extra" -> "INSERT INTO platform_release_targets(release_seq,instance_id,desired_hash,desired_seq,desired_release_id) VALUES(1,'foreign','',1,'')";
                case "empty" -> "DELETE FROM platform_release_targets";
                default -> "DELETE FROM platform_release_events WHERE type='targets_bound'";
            });
        }
        assertNull(service.runtimePlatformConfig());
        var before = store.release(1);
        assertEquals("target_evidence_missing", service.release(1).liveHealth().feedBlocker());
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(1));
        assertEquals(before, store.release(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"confirmed", "build_confirmed", "recovery_requested"})
    void originalCommandSuppliesMembershipForLegacyInstallations(String type) throws Exception {
        activateVehicleRelease();
        store.addReleaseEvent(1L, type, "", "", "", Map.of("targets", runtime.instanceIds()));
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.executeUpdate("DELETE FROM platform_release_events WHERE type='targets_bound'");
        }
        runtime.status = null;
        assertEquals("unverified", service.release(1).liveHealth().state());
        assertNotNull(service.runtimePlatformConfig());
    }

    @Test void auditRetryRejectsForeignPredecessorWithSameHash() {
        var initial = service.activeManifest();
        activateVehicleRelease();
        var foreign = initial.withRelease(0,"foreign");
        assertEquals(initial.contentHash(),foreign.contentHash());
        store.setSetting("platform_desired_manifest",canonical(foreign));
        store.setSetting("platform_desired_release_seq","0");
        assertNull(service.runtimePlatformConfig());
        assertConflict(() -> service.retryRelease(1));
        assertEquals("foreign",service.desiredManifest().releaseId(),"unverified identity was silently replaced");
        assertNull(service.runtimePlatformConfig());
    }

    @Test void auditConflictingActivationProof() {
        var car = activateVehicleRelease();
        store.addReleaseEvent(1L,"active","","","",Map.of("contentHash",car.contentHash(),"releaseId","other"));
        assertNull(service.runtimePlatformConfig(), "contradictory activations served");
        assertConflict(() -> service.retryRelease(1));
        assertFalse(service.bookkeepingReleaseAllowed());
    }

    @Test void auditPendingCannotBypassBlockedProjection() {
        var initial=service.activeManifest();
        var car=vehicleCandidate().manifest().withRelease(1,"windows");
        recordRelease(car,null,initial.contentHash(),"pending");
        store.setSetting("platform_desired_manifest",canonical(initial));
        store.setSetting("platform_desired_release_seq","0");
        runtime.status=new RuntimeManifestClient.Status("active",List.of(installed("gw-east",car),installed("gw-west",car)));
        assertFalse(service.release(1).liveHealth().feedBlocker().isEmpty());
        var before = store.release(1);
        assertConflict(() -> service.refreshReceipts(1));
        assertEquals(before, store.release(1));
        assertEquals(0,service.activeReleaseSeq(),"refresh performed implicit projection repair");
    }

    private static void assertConflict(Runnable action) {
        var error = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(409, error.getStatusCode().value());
    }

    @Test void initialPublicationAndFeedAgreeOnEveryProjectionCombination() {
        var base = service.activeManifest();
        var future = canonical(base.withRelease(9, "foreign"));
        var foreign = canonical(base.withRelease(0, "foreign"));
        var bodies = List.of("", canonical(base), foreign, future, "{", "null", " ");
        var pointers = List.of("0", "9", "invalid", "-1", "00");
        for (String body : bodies) for (String pointer : pointers) {
            store.setSetting("platform_desired_manifest", body);
            store.setSetting("platform_desired_release_seq", pointer);
            boolean expected = (body.isEmpty() || body.equals(canonical(base))) && pointer.equals("0");
            assertEquals(expected, service.runtimePlatformConfig() != null);
            assertEquals(expected, service.bookkeepingReleaseAllowed());
            assertEquals(body, store.setting("platform_desired_manifest", ""));
            assertEquals(0, store.latestReleaseSeq());
        }
    }

    @Test void projectionMatrixSeparatesInspectionRepairAndAdvancement() {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, base.contentHash());
        var manifests = new PlatformManifests(store, runtime);
        var transitions = new ReleaseTransitions(store, manifests);
        var members = runtime.instanceIds();
        var bodies = List.of(canonical(car), canonical(base), "", canonical(base.withRelease(0, "foreign")),
                canonical(car.withRelease(1, "foreign")), canonical(car.withRelease(9, "future")), "{", "null", " ");
        var pointers = List.of("1", "0", "", "9", "-1", "01", "bad", " ");
        legacy.transaction(() -> {
            for (String state : ReleaseTransitions.OPEN) {
                store.updateReleaseStatus(1, state, null);
                for (int i = 0; i < bodies.size(); ++i) for (int j = 0; j < pointers.size(); ++j) {
                    store.setSetting("platform_desired_manifest", bodies.get(i));
                    store.setSetting("platform_desired_release_seq", pointers.get(j));
                    if (i < 3 && j < 3) {
                        assertEquals(i == 0 && j == 0, transitions.inspectPending(1, members).projected());
                    } else assertConflict(() -> transitions.inspectPending(1, members));
                    if (i == 0 && j == 0) assertEquals(car, transitions.pending(1, members).manifest());
                    else assertConflict(() -> transitions.pending(1, members));
                }
            }
            return null;
        });
    }

    @Test void recoveryAndRefreshCannotRepairAnIncompleteProjection() {
        var base = service.activeManifest();
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        recordRelease(car, null, base.contentHash(), "partial");
        int sent = notified.size();
        var before = store.release(1);
        for (var receipts : List.of(List.of(installed("gw-east", base), installed("gw-west", car)),
                                    List.of(installed("gw-east", car), installed("gw-west", car)))) {
            runtime.status = new RuntimeManifestClient.Status("active", receipts);
            assertConflict(() -> service.recoverRelease(1, new RecoverRequest(true, "check", "admin", "session")));
            assertConflict(() -> service.refreshReceipts(1));
            assertConflict(service::runtimePlatformConfig);
            assertFalse(service.bookkeepingReleaseAllowed());
            assertEquals(before, store.release(1));
            assertEquals(1, store.latestReleaseSeq());
            assertEquals(sent, notified.size());
        }
        var repaired = service.retryRelease(1);
        assertEquals("active", repaired.status());
        assertEquals(1, repaired.events().stream().filter(e -> e.type().equals("desired_repaired")).count());
        assertEquals(sent + 1, notified.size());
    }

    @Test void activeRepairChecksBothProjectionsAgainstThePersistedNonInitialParent() {
        var base = service.activeManifest();
        var car = activateVehicleRelease();
        var next = base.withRelease(2, "disable");
        projectPending(next, 1L, car.contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", next), installed("gw-west", next)));
        assertEquals("active", service.refreshReceipts(2).status());
        var before = store.release(2);
        for (var slot : List.of("active", "desired")) {
            String key = "platform_" + slot + "_manifest";
            store.setSetting(key, canonical(car.withRelease(1, "foreign")));
            assertConflict(() -> service.retryRelease(2));
            assertEquals(before, store.release(2));
            store.setSetting(key, canonical(car));
            assertEquals("active", service.retryRelease(2).status());
            assertEquals(canonical(next), store.setting(key, ""));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "duplicate", "wrongHash", "empty", "premature"})
    void activationProofMustBeUniqueAndMatchPhase(String defect) throws Exception {
        var car = vehicleCandidate().manifest().withRelease(1, "windows");
        projectPending(car, null, service.activeManifest().contentHash());
        runtime.status = new RuntimeManifestClient.Status("active", List.of(
                installed("gw-east", car), installed("gw-west", car)));
        boolean pending = defect.equals("premature");
        if (!pending) assertEquals("active", service.refreshReceipts(1).status());
        if (defect.equals("missing")) {
            try (var db = legacy.connect(); var sql = db.createStatement()) {
                assertEquals(1, sql.executeUpdate("DELETE FROM platform_release_events WHERE type='active'"));
            }
        } else store.addReleaseEvent(1L, "active", "", "", "", defect.equals("empty") ? Map.of()
                : Map.of("releaseId", car.releaseId(), "contentHash",
                        defect.equals("wrongHash") ? "invalid" : car.contentHash()));
        var before = store.release(1);
        if (pending) {
            assertConflict(() -> service.refreshReceipts(1));
            assertConflict(service::runtimePlatformConfig);
        } else {
            assertNull(service.runtimePlatformConfig());
            assertFalse(service.refreshReceipts(1).liveHealth().feedBlocker().isEmpty());
        }
        assertFalse(service.bookkeepingReleaseAllowed());
        assertConflict(() -> service.retryRelease(1));
        assertEquals(before, store.release(1));
    }

    @Test void startupAlignmentWillNotRewriteAnUnverifiedInitialProjection() {
        var base = service.activeManifest();
        var stale = canonical(base.withRelease(7, "future"));
        store.setSetting("platform_desired_manifest", stale);
        // Trigger the initial compiler path as on a legacy installation.
        var draft = RuntimeManifest.create("gw-east", "", 0, 0, "ok", "",
                List.of(), List.of(), List.of(), "amap", Map.of(), DeepSeekLlmProvider.MODEL).withRelease(0, "initial");
        store.setSetting("platform_active_manifest", canonical(draft));
        service.alignInitialBaselineBuild();
        assertEquals(stale, store.setting("platform_desired_manifest", ""));
        assertEquals(draft, service.activeManifest());
        store.setSetting("platform_desired_manifest", canonical(draft));
        service.alignInitialBaselineBuild();
        assertEquals(BUILD, service.activeManifest().buildSha());
        assertEquals(service.activeManifest(), service.desiredManifest());
        assertNotNull(service.runtimePlatformConfig());
    }

    @Test void activeProjectionMatrixDistinguishesServingFromExplicitRepair() {
        var initial = service.activeManifest();
        var car = activateVehicleRelease();
        var row = store.release(1);
        var evidence = new ReleaseEvidence(store, new PlatformManifests(store, runtime));
        // Each field independently holds the committed value, predecessor, absence or a conflict.
        var fields = List.of("platform_active_manifest", "platform_desired_manifest", "platform_active_release_seq",
                "platform_desired_release_seq", "platform_active_release_id");
        var bodies = List.of(canonical(car), canonical(initial), "", canonical(initial.withRelease(0, "foreign")));
        var pointers = List.of("1", "0", "", "9");
        var ids = List.of("windows", "initial", "", "foreign");
        var values = List.of(bodies, bodies, pointers, pointers, ids);
        legacy.transaction(() -> {
            for (int mask = 0; mask < 1024; ++mask) {
                boolean conflict = false;
                for (int i = 0; i < fields.size(); ++i) {
                    int state = (mask >> (2 * i)) & 3;
                    if (state == 3) conflict = true;
                    store.setSetting(fields.get(i), values.get(i).get(state));
                }
                assertEquals(mask == 0, evidence.matches(row, car), "field mask " + mask);
                if (conflict) assertConflict(() -> evidence.requireRepairable(row, car, initial));
                else evidence.requireRepairable(row, car, initial);
            }
            return null;
        });
    }
}
