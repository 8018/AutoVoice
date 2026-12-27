package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class ReleaseAuthorizationTest extends SkillPlatformReleaseFixture {
    enum Race { CANCEL, EXPIRE, REMOVE_EVIDENCE, REPLACE_TASK, CONFIRM_FIRST }

    @Test void snapshotHasNoWriteOrStoreEscapeAndEnforcesQueryOnly() {
        var allowed = Set.of("release", "releases", "releaseWatermark", "latestReleaseSeq", "setting",
                "revocationWatermarks", "connectionRevision", "migrationAllowed", "activeManifest",
                "manifestForHash", "promptForManifest", "publishedPrompt", "requireTransaction");
        for (var method : ReleaseReadView.class.getDeclaredMethods())
            assertTrue(allowed.contains(method.getName()), method::toString);
        var snapshots = new ReleaseSnapshots(store);
        snapshots.read(view -> {
            view.requireTransaction();
            assertThrows(IllegalStateException.class, () -> store.setSetting("snapshot_probe", "rejected"));
            return null;
        });
        assertNull(store.setting("snapshot_probe", null));
        assertThrows(IllegalStateException.class, legacy::requireTransaction);
    }

    @Test void adminCookieCannotReadGatewayProjectionAndAnonymousCannotReadOrRefresh() throws Exception {
        var sessions = new AdminSessionStore(System::currentTimeMillis, 60_000);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new SkillPlatformController(service), new SkillPlatformRuntimeController(service))
                .addInterceptors(new AdminAuthInterceptor(sessions, "gateway")).build();
        var active = service.activeManifest();
        var notices = List.copyOf(notified);
        runtime.beforeReturn = () -> fail("unauthorized requests must not poll");
        mvc.perform(get("/api/admin/platform/releases")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/platform/releases/1/refresh")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/skills/platform-config")
                .cookie(new jakarta.servlet.http.Cookie(AdminController.COOKIE_NAME, sessions.create())))
                .andExpect(status().isForbidden());
        assertEquals(0, store.releaseWatermark());
        assertEquals(active, service.activeManifest());
        assertEquals(notices, notified);
    }

    @Test void missingApprovalOrEvidenceCannotStartConfirmation() throws Exception {
        setupWeatherSkill();
        var view = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var active = service.activeManifest();
        var notices = List.copyOf(notified);
        runtime.beforeReturn = () -> fail("must authorize before polling");
        for (boolean approved : List.of(false, true)) {
            var error = assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(
                    view.candidate().candidateHash(), new ConfirmRequest(approved, "review", "k", "admin", "s", null)));
            assertEquals(approved ? 412 : 400, error.getStatusCode().value());
            assertEquals(0, store.releaseWatermark());
            assertEquals(active, service.activeManifest());
            assertEquals(notices, notified);
        }
    }

    @Test void staleOkReceiptCannotAlignARevokedInitialCatalog() throws Exception {
        var aligned = store.setting("platform_initial_alignment", "");
        var bootstrap = store.setting("platform_initial_bootstrap", "");
        assertEquals(SkillPlatformModel.canonical(service.activeManifest()), aligned);
        assertEquals(store.migrationReport().initialManifestHash(), bootstrap);
        setupWeatherSkill();
        var initial = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}")
                .candidate().manifest().withRelease(0, "initial");
        store.setSetting("platform_active_manifest", SkillPlatformModel.canonical(initial));
        runtime.installation = ReleaseBuildEvidence.onBuild(initial, "c".repeat(64),
                service.promptForManifest(initial, "business"), service.promptForManifest(initial, "chat"));
        service.revokeCredential("amap-maps", "admin", "s");
        service.alignInitialBaselineBuild();
        assertEquals(initial, service.activeManifest());
        assertTrue(service.runtimePlatformConfig().revokedConnections().contains("amap-maps"));
        assertEquals(aligned, store.setting("platform_initial_alignment", ""));
        assertEquals(bootstrap, store.setting("platform_initial_bootstrap", ""));
        assertEquals("[]", store.setting("platform_initial_witnesses", "[]"));
    }

    private RuntimeManifestClient.Receipt receipt(String id, RuntimeManifest actual, String reason) {
        return new RuntimeManifestClient.Receipt(id, reason.isEmpty() ? "active" : "pending", actual.buildSha(),
                2, actual.contentHash(), reason, actual.releaseSeq(), actual.releaseId());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void buildUpgradeRequiresExactReceiptsBeforeAndAfter(boolean single) {
        var members = single ? List.of("gw-east") : runtime.instanceIds();
        var gateway = new FakeRuntime(legacy) {
            @Override public List<String> instanceIds() { return members; }
        };
        gateway.installation = runtime.installation;
        service = new SkillPlatformService(legacy, store, config, gateway, evaluations, notified::add);
        var initial = service.activeManifest();
        var original = initial.withRelease(1, "first");
        new ReleaseWriter(store).create(original, 0L, initial.contentHash(), original.contentHash(),
                "pending", null, "first", "admin", "s", null, null, members);
        SkillPlatformReleaseFixture.migratedCommand(store, original, initial.contentHash());
        store.setSetting("platform_desired_manifest", SkillPlatformModel.canonical(original));
        store.setSetting("platform_desired_release_seq", "1");
        gateway.status = new RuntimeManifestClient.Status("active",
                members.stream().map(id -> receipt(id, original, "")).toList());
        assertEquals("active", service.refreshReceipts(1).status());
        var build = "c".repeat(single ? 40 : 64);
        var upgraded = ReleaseBuildEvidence.onBuild(original, build, service.promptForManifest(original, "business"),
                service.promptForManifest(original, "chat"));
        String reason = "candidate_digest_changed";
        for (var bad : List.of(upgraded.withChatPrompt("changed"), upgraded.withRelease(1, "other"), original)) {
            gateway.status = new RuntimeManifestClient.Status("pending", members.stream()
                    .map(id -> receipt(id, id.equals("gw-east") ? bad : upgraded, reason)).toList());
            assertEquals("", service.release(1).liveHealth().availableBuild());
            assertThrows(ResponseStatusException.class, () -> service.confirmBuild(1, build, "admin", "s"));
            assertEquals(1, store.latestReleaseSeq());
        }
        gateway.status = new RuntimeManifestClient.Status("pending",
                members.stream().map(id -> receipt(id, upgraded, reason)).toList());
        assertEquals(build, service.release(1).liveHealth().availableBuild());
        assertThrows(ResponseStatusException.class, () -> service.confirmBuild(1, BUILD, "admin", "s"));
        assertEquals("pending", service.confirmBuild(1, build, "admin", "s").status());
        assertEquals(original, service.activeManifest());
        var desired = service.desiredManifest();
        assertEquals(upgraded.contentHash(), desired.contentHash());
        gateway.status = new RuntimeManifestClient.Status("active",
                members.stream().map(id -> receipt(id, desired, "")).toList());
        assertEquals("active", service.refreshReceipts(2).status());
        assertEquals(desired, service.activeManifest());
    }

    @ParameterizedTest @EnumSource(Race.class)
    void authorizationAtCommit(Race race) throws Exception {
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var now = new AtomicLong(System.currentTimeMillis());
        var gate = new FakeRuntime(legacy) {
            @Override public Status status() {
                assertThrows(IllegalStateException.class, legacy::requireTransaction, "network I/O under write transaction");
                entered.countDown();
                try { assertTrue(finished.await(30, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return status;
            }
        };
        gate.installation = runtime.installation;
        gate.status = runtime.status;
        service = new SkillPlatformService(legacy, store, config, gate, evaluations, notified::add, now::get);
        setupWeatherSkill();
        var view = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        var hash = view.candidate().candidateHash();
        if (race == Race.EXPIRE) service.saveCase(new CaseInput("W01", 0, caseById.get("W01")));
        var suite = suiteHash();
        var task = runRegression(view, suite);
        assertTrue(service.readiness(hash).ready());
        var request = new ConfirmRequest(true, "review", "key", "tester", "s", null);
        var before = service.desiredManifest();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cmd = executor.submit(() -> service.confirmCandidate(hash, request));
            try {
                assertTrue(entered.await(30, TimeUnit.SECONDS));
                switch (race) {
                    case CANCEL -> assertTrue(service.cancelTask(task.taskId()).cancelled());
                    case EXPIRE -> {
                        ObjectNode changed = caseById.get("W01").deepCopy();
                        changed.put("input", "明天杭州带伞吗？");
                        service.saveCase(new CaseInput("W01", 1, changed));
                        assertFalse(service.readiness(hash).ready());
                    }
                    case REMOVE_EVIDENCE -> {
                        try (var db = legacy.connect(); var sql = db.prepareStatement(
                                "DELETE FROM platform_evidence WHERE task_id=?")) {
                            sql.setString(1, task.taskId());
                            assertTrue(sql.executeUpdate() > 0);
                        }
                        assertFalse(service.readiness(hash).ready());
                    }
                    case REPLACE_TASK -> {
                        now.incrementAndGet();
                        onlyRegression(view, suite);
                        assertTrue(service.readiness(hash).ready());
                    }
                    case CONFIRM_FIRST -> { }
                }
                assertEquals(0, store.latestReleaseSeq());
            } finally { finished.countDown(); }
            if (race == Race.CONFIRM_FIRST) {
                var result = cmd.get(30, TimeUnit.SECONDS);
                assertTrue(service.cancelTask(task.taskId()).cancelled());
                var replay = service.confirmCandidate(hash, request);
                assertEquals(result.releaseId(), replay.releaseId());
                assertEquals(result.events(), replay.events());
                assertEquals(1, service.runtimePlatformConfig().releaseSeq());
                assertEquals(1, store.latestReleaseSeq());
            } else {
                var failure = assertThrows(ExecutionException.class, () -> cmd.get(30, TimeUnit.SECONDS));
                assertInstanceOf(ResponseStatusException.class, failure.getCause());
                assertEquals(0, store.latestReleaseSeq());
                assertEquals(before, service.desiredManifest());
                assertEquals(0, service.runtimePlatformConfig().releaseSeq());
                assertNull(store.releaseByIdempotency("key"));
            }
        }
    }
}
