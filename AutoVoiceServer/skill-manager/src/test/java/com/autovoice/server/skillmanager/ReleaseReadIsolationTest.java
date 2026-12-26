package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ReleaseReadIsolationTest extends SkillPlatformReleaseFixture {
    private static final String WEATHER = "{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}";
    private static final String WITH_PROMPT = "{\"prompts\":[\"business\"]," + WEATHER.substring(1);

    private static RuntimeManifestClient.Receipt receipt(String instance, RuntimeManifest manifest) {
        return new RuntimeManifestClient.Receipt(instance, "active", manifest.buildSha(), 2, manifest.contentHash(),
                "", manifest.releaseSeq(), manifest.releaseId());
    }

    private void receipts(RuntimeManifest east, RuntimeManifest west) {
        runtime.status = new RuntimeManifestClient.Status(east.equals(west) ? "active" : "partial",
                List.of(receipt("gw-east", east), receipt("gw-west", west)));
    }

    private void confirm(String changes, String key) throws Exception {
        var view = candidate(changes);
        runRegression(view, suiteHash());
        assertEquals("pending", service.confirmCandidate(view.candidate().candidateHash(),
                new ConfirmRequest(true, "test", key, "admin", "session", null)).status());
    }

    private void activate() {
        var pending = service.desiredManifest();
        receipts(pending, pending);
        assertEquals("active", service.refreshReceipts(pending.releaseSeq()).status());
    }

    private void draft(String value) {
        service.savePrompt("business", value, service.promptState("business").latestRevision(), "admin");
    }

    private void assertPrompt(PromptState expected) {
        var state = service.promptState(expected.scope());
        assertEquals(expected.activeValue(), state.activeValue());
        assertEquals(expected.activeValue(), service.rawPrompt(expected.scope()));
        assertEquals(expected.activeRevision(), state.activeRevision());
        assertEquals(expected.activeEffectiveValue(), state.activeEffectiveValue());
        assertEquals(expected.activeHash(), state.activeHash());
    }

    @Test void partialRecoveryCannotContaminateAnUnrelatedCandidate() throws Exception {
        var initial = service.activeManifest();
        var before = service.promptState("business");
        setupWeatherSkill();
        draft("failed prompt");
        confirm(WITH_PROMPT, "failed");
        var pending = service.desiredManifest();
        assertEquals("failed prompt", service.runtimePlatformConfig().businessPrompt());
        receipts(pending, initial);
        assertEquals("partial", service.refreshReceipts(1).status());
        service.recoverRelease(1, new RecoverRequest(true, "restore", "admin", "session"));
        activate();
        assertEquals(before.activeEffectiveValue(), service.runtimePlatformConfig().businessPrompt());
        assertEquals(before.activeValue(), store.setting("platform_business_prompt_raw", "missing"));
        assertEquals(before.activeRevision().toString(), store.setting("platform_business_active_revision", ""));
        assertEquals(initial.promptHash(), candidate(WEATHER).candidate().manifest().promptHash());
        assertPrompt(before);
        assertEquals("failed prompt", service.promptState("business").candidate().value());
    }

    @Test void onlyActivationPublishesTheReviewedRevisionEvenIfLaterDraftsRepeatIt() throws Exception {
        setupWeatherSkill();
        var initial = service.promptState("business");
        draft("reviewed");
        int selected = service.latestPromptRevision("business");
        confirm(WITH_PROMPT, "publish");
        assertPrompt(initial);
        draft("unreviewed");
        draft("reviewed");
        draft("latest");
        assertPrompt(initial);
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_prompt BEFORE INSERT ON settings " +
                    "WHEN NEW.key='platform_chat_prompt' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, this::activate);
            assertEquals(0, service.activeReleaseSeq());
            assertEquals(initial.activeValue(), store.setting("platform_business_prompt_raw", "missing"));
            assertPrompt(initial);
            sql.execute("DROP TRIGGER fail_prompt");
        }
        activate();
        var state = service.promptState("business");
        assertEquals(selected, state.activeRevision());
        assertEquals("reviewed", state.activeValue());
        assertEquals("reviewed", state.activeEffectiveValue());
        assertEquals("latest", state.candidate().value());
        assertEquals(service.activeManifest().promptHash(), candidate(WEATHER).candidate().manifest().promptHash());
    }

    @Test void workspaceNeverAlignsTheInitialBuild() throws Exception {
        var before = service.activeManifest();
        runtime.installation = RuntimeManifest.create("gw-east", "c".repeat(64), 2, 1, "ok",
                service.promptForManifest(before, "business"), service.promptForManifest(before, "chat"),
                before.sources(), before.chatSources(), before.skills(), before.routes(), before.grants(),
                before.capabilities(), before.bindings(), before.searchProvider(), before.policy(), before.model(), 0, "initial");
        var original = database();
        new SkillPlatformController(service).workspace();
        assertEquals(original, database());
        assertEquals(before, service.activeManifest());
        setupWeatherSkill();
        draft("unselected");
        assertEquals(runtime.installation.buildSha(), candidate(WEATHER).candidate().manifest().buildSha());
        assertEquals(before.promptHash(), service.activeManifest().promptHash());
    }

    @Test void missingHistoryCannotCauseReadSideMigration() throws Exception {
        try (var connection = legacy.connect(); var sql = connection.createStatement()) {
            sql.executeUpdate("DELETE FROM platform_prompts");
        }
        store.setSetting("platform_chat_active_revision", "0");
        var original = database();
        var controller = new SkillPlatformController(service);
        assertNull(controller.prompt("chat").activeRevision());
        controller.workspace();
        assertEquals(original, database());
    }

    @Test void evenAnInconsistentRuntimeClientCannotSupersedeAnUnrelatedBaseline() throws Exception {
        setupWeatherSkill();
        var view = candidate(WEATHER);
        runRegression(view, suiteHash());
        runtime.installation = service.activeManifest().withRelease(9, "unrelated");
        receipts(runtime.installation, runtime.installation);
        assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(view.candidate().candidateHash(),
                new ConfirmRequest(true, "test", "foreign", "admin", "session", null)));
        assertEquals(0, store.latestReleaseSeq());
    }

    @Test void allPlatformReadsLeaveTablesEventsAndNotificationsAlone() throws Exception {
        setupWeatherSkill();
        var view = candidate(WEATHER);
        var row = (com.fasterxml.jackson.databind.node.ObjectNode) caseById.get("W01").deepCopy();
        row.putArray("modelTurns").addObject().putArray("choices").addObject()
                .putObject("message").put("content", "带伞");
        service.saveCase(new CaseInput("READ01", 0, row.put("caseId", "READ01")));
        var task = runRegression(view, suiteHash());
        String hash = view.candidate().candidateHash();
        service.confirmCandidate(hash, new ConfirmRequest(true, "test", "reads", "admin", "session", null));
        receipts(service.desiredManifest(), service.desiredManifest());
        var original = database();
        var notifications = List.copyOf(notified);
        var api = new SkillPlatformController(service);
        api.workspace();
        api.skills();
        api.skill("umbrella");
        api.connections();
        api.connectionImpact("amap-maps");
        api.tools();
        api.toolRevisions("amap-maps", "maps_weather");
        api.prompt("business");
        api.prompt("chat");
        api.cases();
        api.caseHistory("READ01");
        api.candidates();
        api.candidate(hash);
        api.readiness(hash);
        api.summaryForCandidate(hash);
        api.tasks();
        api.task(task.taskId());
        api.taskSummary(task.taskId());
        api.releases();
        api.release(1);
        var feed = new SkillPlatformRuntimeController(service);
        assertTrue(feed.revocations().getBody().isEmpty());
        var release = feed.platformConfig().getBody();
        var enabled = new SkillService(legacy, notified::add, System::currentTimeMillis, runtime).list(true);
        assertEquals(1, enabled.size());
        assertEquals(release.releaseId(), enabled.getFirst().releaseId());
        assertEquals(original, database());
        assertEquals(notifications, notified);
    }

    private Map<String, List<List<String>>> database() throws Exception {
        var result = new TreeMap<String, List<List<String>>>();
        try (var connection = legacy.connect(); var sql = connection.createStatement();
             var tables = sql.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
            while (tables.next()) {
                String table = tables.getString(1);
                var rows = new ArrayList<List<String>>();
                try (var read = connection.createStatement();
                     var data = read.executeQuery("SELECT * FROM \"" + table.replace("\"", "\"\"") + "\"")) {
                    int count = data.getMetaData().getColumnCount();
                    while (data.next()) {
                        var values = new ArrayList<String>();
                        for (int index = 1; index <= count; index++) values.add(data.getString(index));
                        rows.add(values);
                    }
                }
                result.put(table, rows);
            }
        }
        return result;
    }

    @Test void rollbackRestoresTheOriginalRevisionAndDoesNotAdoptChatDrafts() throws Exception {
        setupWeatherSkill();
        draft("v1");
        var chat = service.promptState("chat");
        confirm(WITH_PROMPT, "first");
        activate();
        var first = service.promptState("business");
        draft("v2");
        confirm("{\"prompts\":[\"business\"]}", "second");
        activate();
        draft("v1");
        service.savePrompt("chat", "draft chat", chat.latestRevision(), "admin");
        var rollback = service.createRollbackCandidate(1);
        assertEquals(first.activeHash(), rollback.candidate().manifest().promptHash());
        runRegression(rollback, suiteHash());
        service.confirmCandidate(rollback.candidate().candidateHash(),
                new ConfirmRequest(true, "rollback", "rollback", "admin", "session", null));
        assertEquals("v2", service.promptState("business").activeValue());
        activate();
        assertPrompt(first);
        assertPrompt(chat);
        assertEquals(first.activeHash(), candidate(WEATHER).candidate().manifest().promptHash());
    }

    @Test void mismatchedPromptRevisionCannotBeServedOrActivated() throws Exception {
        setupWeatherSkill();
        draft("reviewed");
        confirm(WITH_PROMPT, "pinned");
        var desired = service.desiredManifest();
        receipts(desired, desired);
        store.setSetting(PlatformManifests.promptKey(desired, "business"), "1");
        var rejected = assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
        assertEquals(409, rejected.getStatusCode().value());
        assertThrows(ResponseStatusException.class, () -> service.refreshReceipts(desired.releaseSeq()));
        assertEquals(0, service.activeReleaseSeq());
    }
}
