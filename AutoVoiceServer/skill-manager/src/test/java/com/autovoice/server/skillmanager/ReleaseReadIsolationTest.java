package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.BusyHandler;
import org.sqlite.SQLiteConnection;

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

    @Test void releaseReadsCannotReachCommandCapabilities() {
        var forbidden = Set.of(SkillPlatformStore.class, SqliteSkillStore.class, PlatformManifests.class,
                ReleaseWriter.class, ReleaseProjection.class, SkillWebhookNotifier.class,
                SkillPlatformReleaseCoordinator.class, SkillPlatformReleaseStore.class, RuntimeManifestClient.class);
        for (var type : List.of(ReleaseQueries.class, ReleaseObservation.class, ReleaseEvidence.class, RuntimePlatformFeed.class,
                ReleaseBuildEvidence.class, ReleaseCommandEvidence.class, ReleaseTransitions.class,
                PublishedConnections.class)) {
            for (var field : type.getDeclaredFields())
                assertFalse(forbidden.contains(field.getType()), field::toString);
        }
    }

    @Test void corruptedManifestIdentityCannotBeRepairedByQueries() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        activate();
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE platform_releases SET release_id='foreign' WHERE seq=1"));
        }
        var before = database();
        var notices = List.copyOf(notified);
        runtime.beforeReturn = () -> assertThrows(IllegalStateException.class, legacy::requireTransaction);
        assertThrows(ResponseStatusException.class, service::releases);
        assertThrows(ResponseStatusException.class, () -> service.release(1));
        assertEquals(before, database());
        assertEquals(notices, notified);
        assertEquals(1, service.activeReleaseSeq());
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

    // Hold only the first response. Commands and other reads must remain free to use the same client.
    private <T> T whileObserving(Callable<T> query, Runnable command) throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        runtime.beforeReturn = () -> {
            if (!first.compareAndSet(true, false)) return;
            entered.countDown();
            try { assertTrue(resume.await(30, TimeUnit.SECONDS)); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(query);
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "query did not reach runtime");
                pool.submit(command).get(8, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
                runtime.beforeReturn = () -> {};
            }
            return pending.get(10, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void slowObservationDoesNotSerializeReceiptsOrAttachStaleHealth(boolean list) throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var desired = service.desiredManifest();
        receipts(desired, desired);
        var observed = whileObserving(() -> list ? service.releases().getFirst() : service.release(1),
                this::activate);
        assertEquals("active", observed.status());
        assertEquals("unverified", observed.liveHealth().state());
        assertTrue(observed.liveHealth().targets().stream().allMatch(t -> t.ackSeq() == 0));
        assertEquals("active", service.release(1).liveHealth().state());
        assertEquals(store.release(1).events(), observed.events());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rolloverDuringObservationKeepsHealthOffHistoryAndNewHead(boolean list) throws Exception {
        var initial = service.activeManifest();
        setupWeatherSkill();
        confirm(WEATHER, "one");
        receipts(service.desiredManifest(), initial);
        assertEquals("partial", service.refreshReceipts(1).status());
        var result = whileObserving(() -> list ? service.releases() : List.of(service.release(1)),
                () -> service.recoverRelease(1, new RecoverRequest(true, "restore", "admin", "session")));
        if (list) {
            assertEquals(2, result.getFirst().seq());
            assertEquals("unverified", result.getFirst().liveHealth().state());
            assertEquals("", result.getFirst().liveHealth().availableBuild());
        }
        assertEquals(store.release(1), result.getLast());
        runtime.beforeReturn = () -> fail("historical detail must be local");
        assertEquals(result.getLast(), service.release(1));
    }

    @Test void stableSequenceDoesNotPermitStaleMembersOrRevocationState() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        activate();
        var original = store.release(1);
        var members = runtime.configuredInstances;
        var drift = whileObserving(() -> service.release(1), () -> runtime.configuredInstances = List.of("gw-west"));
        assertTrue(drift.liveHealth().anomalies().contains("membership_changed"));
        assertTrue(drift.liveHealth().targets().stream().allMatch(target -> target.ackSeq() == 0));
        runtime.configuredInstances = members;
        var stale = whileObserving(() -> service.releases().getFirst(),
                () -> service.revokeCredential("amap-maps", "admin", "s"));
        assertEquals(original, store.release(1));
        assertEquals("unverified", stale.liveHealth().state());
        assertEquals("", stale.liveHealth().availableBuild());
        assertEquals("", stale.liveHealth().recoveryBuild());
    }

    @Test void emptyOrUnknownReleaseDoesNotPollInstances() {
        runtime.beforeReturn = () -> fail("no release to observe");
        assertTrue(service.releases().isEmpty());
        assertThrows(ResponseStatusException.class, () -> service.release(99));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revocationDuringRefreshDiscardsPartialAndCompleteReceipts(boolean complete) throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var original = store.release(1);
        var desired = service.desiredManifest();
        receipts(desired, complete ? desired : service.activeManifest());
        var result = whileObserving(() -> service.refreshReceipts(1),
                () -> service.revokeCredential("amap-maps", "admin", "local"));
        assertTrue(new PublishedConnections(ReleaseSnapshots.view(store)).revoked(desired));
        assertEquals(original, store.release(1), "no ACK, status, event or timestamp from a stale poll");
        assertEquals("unverified", result.liveHealth().state());
        assertEquals(0, service.activeReleaseSeq());
    }

    @Test void concurrentDraftAndRefreshCommitWithoutBlockingReaders() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        receipts(service.desiredManifest(), service.desiredManifest());
        var initial = service.promptState("business");
        var entered = new CountDownLatch(1);
        var contended = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        // Observe actual SQLite contention on a second store, independent of journal mode
        // or worker scheduling. Retry once, after the first transaction has closed.
        var drafts = new SqliteSkillStore(dir.resolve("platform-release.db").toString()) {
            @Override Connection connect() throws SQLException {
                var db = super.connect();
                if (db instanceof SQLiteConnection) BusyHandler.setHandler(db, new BusyHandler() {
                    @Override protected int callback(int retries) throws SQLException {
                        contended.countDown();
                        try { return retries == 0 && committed.await(15, TimeUnit.SECONDS) ? 1 : 0; }
                        catch (InterruptedException e) { throw new SQLException(e); }
                    }
                });
                return db;
            }
        };
        try (var editor = new SkillPlatformService(drafts, new SkillPlatformStore(drafts),
                    new ConfigService(drafts, id -> {}), runtime, evaluations, notified::add);
             var worker = new SkillPlatformService(legacy, store, config, runtime, evaluations, notified::add, () -> {
                 if (armed.compareAndSet(true, false)) {
                     entered.countDown();
                     try { assertTrue(contended.await(15, TimeUnit.SECONDS)); }
                     catch (InterruptedException e) { throw new AssertionError(e); }
                 }
                 return System.currentTimeMillis();
             }); var pool = Executors.newFixedThreadPool(2)) {
            armed.set(true);
            var refresh = pool.submit(() -> worker.refreshReceipts(1));
            Future<PromptState> draft;
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(initial, service.promptState("business"));
                draft = pool.submit(() -> editor.savePrompt("business", "only a new draft",
                        initial.latestRevision(), "admin"));
                assertEquals("active", refresh.get(20, TimeUnit.SECONDS).status());
            } finally {
                committed.countDown();
            }
            assertEquals(initial.latestRevision() + 1, draft.get(10, TimeUnit.SECONDS).latestRevision());
            assertEquals("only a new draft", service.promptState("business").candidate().value());
            assertPrompt(initial);
            assertEquals(1, service.activeReleaseSeq());
            assertEquals(1, store.release(1).events().stream().filter(e -> "active".equals(e.type())).count());
        }
    }

    @Test void draftDoesNotInvalidateCommittedReceiptInputs() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var desired = service.desiredManifest();
        receipts(desired, desired);
        var result = whileObserving(() -> service.refreshReceipts(1), () -> draft("unrelated"));
        assertEquals("active", result.status());
        assertEquals(1, service.activeReleaseSeq());
    }

    @Test void candidateAndGetCanFinishWhileActiveRefreshWaits() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        activate();
        var durable = store.release(1);
        var result = whileObserving(() -> service.refreshReceipts(1), () -> {
            assertEquals("active", service.release(1).status());
            assertDoesNotThrow(() -> candidate(WEATHER));
        });
        assertEquals("active", result.status());
        assertEquals(durable, store.release(1));
    }

    @Test void newerRefreshWinsAndActiveEvidenceCannotBeReplaced() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        receipts(service.desiredManifest(), service.activeManifest());
        var result = whileObserving(() -> service.refreshReceipts(1), this::activate);
        assertEquals("active", result.status());
        assertEquals(1, store.release(1).events().stream().filter(e -> e.type().equals("active")).count());
        assertEquals(store.release(1).targets(), result.targets());
    }

    @Test void racingConfirmationsReturnOneReleaseForTheSameKey() throws Exception {
        setupWeatherSkill();
        var view = candidate(WEATHER);
        runRegression(view, suiteHash());
        String hash = view.candidate().candidateHash();
        var request = new ConfirmRequest(true, "test", "one", "admin", "session", null);
        int initialNotifications = notified.size();
        var result = whileObserving(() -> service.confirmCandidate(hash, request),
                () -> assertEquals(1, service.confirmCandidate(hash, request).seq()));
        assertEquals(1, result.seq());
        assertEquals(initialNotifications + 1, notified.size());
        assertEquals(1, store.latestReleaseSeq());
        assertEquals(1, store.release(1).events().stream().filter(e -> e.type().equals("confirmed")).count());
        assertThrows(ResponseStatusException.class, () -> service.confirmCandidate("wrong", request));
    }

    @Test void pendingMembershipDriftIsDiagnosableButNeverAdvances() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var original = store.release(1);
        var controller = new SkillPlatformController(service);
        for (var members : List.of(List.of("gw-west"), List.of("gw-east", "gw-west", "extra"),
                List.of("gw-east", "gw-east"), List.<String>of())) {
            runtime.configuredInstances = members;
            for (var row : List.of(controller.release(1), controller.releases().getFirst())) {
                assertEquals("pending", row.status());
                assertEquals(2, row.liveHealth().targets().size());
                assertTrue(row.liveHealth().anomalies().contains("membership_changed"));
                assertFalse(row.liveHealth().feedBlocker().isEmpty());
                assertEquals("", row.liveHealth().availableBuild());
            }
            assertThrows(ResponseStatusException.class, () -> service.refreshReceipts(1));
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
            assertEquals(original, store.release(1));
        }
        runtime.configuredInstances = List.of("gw-east", "gw-west");
        activate();
    }

    @Test void changedPinsOrMembersInvalidateThePollBeforeAnyAckIsWritten() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var original = store.release(1);
        var pending = service.desiredManifest();
        receipts(pending, pending);
        var members = runtime.configuredInstances;
        var drift = whileObserving(() -> service.refreshReceipts(1),
                () -> runtime.configuredInstances = List.of("gw-east"));
        assertTrue(drift.liveHealth().anomalies().contains("membership_changed"));
        assertEquals(original, store.release(1));
        runtime.configuredInstances = members;
        var key = PublishedConnections.key(pending);
        var stale = whileObserving(() -> service.refreshReceipts(1), () -> store.setSetting(key, "{}"));
        assertEquals("unverified", stale.liveHealth().state());
        assertFalse(stale.liveHealth().feedBlocker().isBlank());
        assertEquals(original, store.release(1));
        assertEquals(0, service.activeReleaseSeq());
    }

    @Test void failedTargetInsertRollsBackPinsAndReleaseEvidence() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var before = store.release(1);
        var next = service.desiredManifest().withRelease(2, "invalid-targets");
        var key = PublishedConnections.key(next);
        assertNull(store.setting(key, null));
        var original = database();
        var notices = List.copyOf(notified);
        // Deliberately violate the (release_seq, instance_id) unique constraint after freezing.
        var error = assertThrows(IllegalStateException.class, () -> new ReleaseWriter(store).create(
                next, 1L, before.contentHash(), before.candidateHash(), "confirmed", null,
                "test", "actor", "session", "duplicate-targets", null, List.of("east", "east")));
        assertTrue(error.getCause() instanceof java.sql.SQLException);
        assertEquals(original, database());
        assertEquals(notices, notified);
        assertEquals(0, service.activeReleaseSeq());
        assertNull(store.setting(key, null));
        assertEquals(1, store.releaseWatermark());
        assertNull(store.release(2));
        assertEquals(before, store.release(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"refresh", "list", "detail"})
    void identicalUnreachableRefreshInvalidatesEarlierCompletePoll(String request) throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var down = new RuntimeManifestClient.Status("unverified", List.of(
                new RuntimeManifestClient.Receipt("gw-east", "unverified", "", 0, "", "unreachable"),
                new RuntimeManifestClient.Receipt("gw-west", "unverified", "", 0, "", "unreachable")));
        runtime.status = down;
        assertEquals("unverified", service.refreshReceipts(1).status());
        var original = store.release(1);
        var desired = service.desiredManifest();
        receipts(desired, desired);
        var result = whileObserving(() -> switch (request) {
            case "list" -> service.releases().getFirst();
            case "detail" -> service.release(1);
            default -> service.refreshReceipts(1);
        }, () -> {
            runtime.status = down;
            assertEquals("unverified", service.refreshReceipts(1).status());
            assertEquals(original, store.release(1));
        });
        assertEquals("unverified", result.status());
        assertEquals("unverified", result.liveHealth().state());
        assertTrue(result.liveHealth().targets().stream().allMatch(t -> t.ackSeq() == 0));
        assertEquals(original, store.release(1));
        assertEquals(0, service.activeReleaseSeq());
        assertFalse(service.bookkeepingReleaseAllowed());
        assertEquals("unverified", service.release(1).liveHealth().state());
        assertEquals("unverified", service.refreshReceipts(1).status());
        assertEquals(original, store.release(1));
        activate();
        assertTrue(service.bookkeepingReleaseAllowed());
        assertEquals(1, store.release(1).events().stream().filter(e -> e.type().equals("active")).count());
    }

    @Test void receiptVersionUpgradePreservesExistingReleases() throws Exception {
        setupWeatherSkill();
        confirm(WEATHER, "one");
        var original = store.release(1);
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.execute("ALTER TABLE platform_releases DROP COLUMN receipt_version");
        }
        legacy.init();
        legacy.init();
        assertEquals(original, store.release(1));
        assertEquals(0L, legacy.transaction(() -> store.releaseStore().receiptVersion(1)));
        activate();
        legacy.init();
        assertEquals(1L, legacy.transaction(() -> store.releaseStore().receiptVersion(1)));
    }
}
