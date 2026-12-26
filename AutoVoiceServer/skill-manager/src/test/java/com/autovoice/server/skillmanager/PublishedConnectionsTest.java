package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** SQLite -> both controller views -> real client -> replay transport -> real receipt comparison. */
class PublishedConnectionsTest extends SkillPlatformReleaseFixture {
    private static final String ID = "amap-maps";
    private static final String WEATHER = "{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}";
    private static final String INPUT = "我明天去杭州带伞吗？";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<SkillConfig> opened = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private HttpServer server;
    private volatile RuntimeManifest observed;
    private volatile List<SkillResponse> delayed;
    private volatile boolean listUnavailable;
    private volatile boolean nullBody;
    private SkillPlatformClient client;
    private RuntimeManifestClient verifier;
    private String suite;

    @AfterEach void closeServer() { if (server != null) server.stop(0); }

    static jakarta.servlet.http.HttpServletRequest gatewayRequest() {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader(AdminAuthInterceptor.SERVICE_TOKEN_HEADER, "local-only");
        var auth = new AdminAuthInterceptor(null, "local-only");
        assertDoesNotThrow(() -> assertTrue(auth.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(), null)));
        return request;
    }

    private void connect(boolean http) throws Exception {
        var skills = new SkillService(legacy, notified::add, System::currentTimeMillis, runtime);
        var list = new SkillController(skills, legacy, null, false);
        var feed = new SkillPlatformRuntimeController(service);
        if (!http) {
            client = new SkillPlatformClient("", "") {
                @Override public List<SkillConfig> fetchEnabled() throws java.io.IOException {
                    if (listUnavailable) throw new java.io.IOException("list offline");
                    return skills.list(true).stream().map(c -> new SkillConfig(c.id(), c.name(), c.description(),
                            c.scope(), c.mcpUrl(), c.authHeader(), c.authValue(), c.toolsJson(), c.enabled(),
                            c.updatedAt(), c.capabilities())).toList();
                }
                @Override public PlatformConfig fetchPlatformConfig() { return service.runtimePlatformConfig(); }
            };
            return;
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", ex -> {
            try (ex) {
                String path = ex.getRequestURI().toString();
                if (!"local-only".equals(ex.getRequestHeaders().getFirst(SkillPlatformClient.SERVICE_TOKEN_HEADER))) {
                    ex.sendResponseHeaders(401, -1);
                    return;
                }
                if (listUnavailable && path.endsWith("?enabled=true")) {
                    ex.sendResponseHeaders(503, -1);
                    return;
                }
                Object result = switch (path) {
                    case "/api/skills?enabled=true" -> {
                        try { yield delayed == null ? list.list(true, gatewayRequest()) : delayed; }
                        catch (ResponseStatusException failure) {
                            ex.sendResponseHeaders(failure.getStatusCode().value(), -1);
                            yield List.of();
                        }
                    }
                    case "/api/skills/runtime/revocations" -> feed.revocations().getBody();
                    case "/api/west/api/internal/skills/runtime" ->
                        JSON.valueToTree(observed).<com.fasterxml.jackson.databind.node.ObjectNode>deepCopy()
                                .put("instanceId", "gw-west");
                    case "/api/skills/platform-config" -> {
                        try {
                            var response = feed.platformConfig();
                            ex.getResponseHeaders().putAll(response.getHeaders());
                            yield response.getBody();
                        } catch (ResponseStatusException failure) {
                            ex.sendResponseHeaders(failure.getStatusCode().value(), -1);
                            yield null;
                        }
                    }
                    case "/api/internal/skills/runtime" -> observed;
                    default -> throw new IllegalArgumentException(path);
                };
                if (ex.getResponseCode() != -1) return;
                if (result == null && !nullBody) {
                    ex.sendResponseHeaders(204, -1);
                    return;
                }
                var body = JSON.writeValueAsBytes(result);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new SkillPlatformClient(url, "local-only", dir.resolve("gateway.json"));
        verifier = new RuntimeManifestClient(legacy, "local-only", Map.of("gw-east", url, "gw-west", url + "/api/west"));
    }

    private McpSkillRegistry registry() {
        return new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (cfg, timeout) -> {
                    opened.add(cfg);
                    var tool = service.desiredManifest().sources().getFirst().tools().getFirst();
                    return McpToolSession.replay(cfg, Map.of(tool.name(), tool), (name, args) -> {
                        calls.incrementAndGet();
                        return "{}";
                    });
                }, List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)));
    }

    private RuntimeManifest receipt(McpSkillRegistry registry) {
        var m = service.desiredManifest();
        observed = RuntimeReceipt.from(registry.runtimeState(), "gw-east", BUILD,
                m.searchProvider(), m.policy(), m.model());
        return observed;
    }

    private static RuntimeManifestClient.Receipt ack(String id, RuntimeManifest m) {
        return new RuntimeManifestClient.Receipt(id, "active", BUILD, 2, m.contentHash(), "", m.releaseSeq(), m.releaseId());
    }

    private void activate() {
        var m = service.desiredManifest();
        runtime.status = new RuntimeManifestClient.Status("active", List.of(ack("gw-east", m), ack("gw-west", m)));
        assertEquals("active", service.refreshReceipts(m.releaseSeq()).status());
    }

    private void confirm(CandidateView view, String key) {
        runRegression(view, suite);
        service.confirmCandidate(view.candidate().candidateHash(), new ConfirmRequest(true, key, key, "admin", "s", null));
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2})
    void firstPublishBeforeNextPollSurvivesBinaryUpgrade(int buildsBeforeFinal) throws Exception {
        var base = service.activeManifest();
        var business = service.promptForManifest(base, "business");
        var chat = service.promptForManifest(base, "chat");
        var old = RuntimeManifest.create("manager", "a".repeat(64), 1, 0, "ok", business, chat,
                base.sources(), base.chatSources(), base.skills(), base.routes(), base.grants(), base.capabilities(),
                base.bindings(), base.searchProvider(), base.policy(), base.model(), 0, "initial");
        if (buildsBeforeFinal < 2) {
            var migration = store.migrationReport();
            old = service.manifestForHash(migration.initialManifestHash());
            assertEquals("", old.buildSha());
            assertEquals("candidate", old.searchProvider());
            assertEquals(0, old.snapshotVersion());
        }
        service.storeManifestArtifacts(old, business, chat);
        store.setSetting("platform_active_manifest", SkillPlatformModel.canonical(old));
        connect(true);
        try (var hot = registry()) {
            hot.refresh();
            assertEquals(old.contentHash(), hot.platformConfig().contentHash());
            if (buildsBeforeFinal > 0) {
                runtime.installation = RuntimeReceipt.from(hot.runtimeState(), "gw-east", "d".repeat(64),
                        base.searchProvider(), base.policy(), base.model());
                service.alignInitialBaselineBuild();
                assertEquals("d".repeat(64), service.activeManifest().buildSha());
            }
            runtime.installation = RuntimeReceipt.from(hot.runtimeState(), "gw-east", BUILD,
                    base.searchProvider(), base.policy(), base.model());
            observed = runtime.installation;
            service.alignInitialBaselineBuild();
            assertEquals(base.contentHash(), service.activeManifest().contentHash());
            assertTrue(service.activeManifest().managedForRuntime());
            assertEquals("manager", service.activeManifest().instanceId());
            if (buildsBeforeFinal < 2) {
                var evidence = new ReleaseBuildEvidence(store, new PlatformManifests(store, runtime));
                var accepted = new ArrayList<String>();
                store.setSetting("platform_initial_bootstrap", base.contentHash());
                evidence.addInitialPredecessors(base.contentHash(), accepted);
                assertFalse(accepted.contains(old.contentHash()));
                store.setSetting("platform_initial_bootstrap", old.contentHash());
            }
            assertEquals("active", verifier.status().state());
            pending();
            hot.refresh();
            try (var cold = registry()) {
                cold.refresh();
                assertEquals(1, cold.platformConfig().releaseSeq());
                assertEquals(cold.platformConfig(), hot.platformConfig());
            }
            assertEquals("active", receiptAndStatus(hot));
        }
    }

    private String receiptAndStatus(McpSkillRegistry registry) {
        receipt(registry);
        return verifier.status().state();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void revokedUpgradeRequiresFreshEvaluationAndEveryTarget(boolean revertBinary) throws Exception {
        pending();
        activate();
        connect(true);
        String build = "c".repeat(64);
        try (var registry = registry()) {
            registry.refresh();
            var active = service.activeManifest();
            observed = RuntimeReceipt.from(registry.runtimeState(), "gw-east", build,
                    active.searchProvider(), active.policy(), active.model());
            assertTrue(ReleaseBuildEvidence.sameReleaseNewBuild(active, observed));
            service.revokeCredential(ID, "admin", "s");
            registry.refresh();
            evaluatorBuild = revertBinary ? BUILD : build;
            observed = RuntimeReceipt.from(registry.runtimeState(), "gw-east", evaluatorBuild,
                    active.searchProvider(), active.policy(), active.model());
            var east = verifier.status().instances().stream().filter(r -> r.instanceId().equals("gw-east")).findFirst().orElseThrow();
            assertEquals("credential_revoked", east.reason());
            runtime.installation = observed;
            assertThrows(ResponseStatusException.class, () -> service.confirmBuild(1, build, "admin", "s"));
            service.rotateCredential(ID, new ConnectionInput(ID, 2, null, null, null, null,
                    "Authorization", "env:REPLACEMENT", null, true, List.of()), "admin", "s");
            var view = candidate(WEATHER.replace("{", "{\"recoveryBuild\":\"" + evaluatorBuild + "\","));
            assertEquals(evaluatorBuild, view.candidate().manifest().buildSha());
            assertFalse(view.readiness().ready());
            runRegression(view, suite);
            var hash = view.candidate().candidateHash();
            assertTrue(service.readiness(hash).ready(), () -> service.readiness(hash).blockers().toString());
            var request = new ConfirmRequest(true, "rotation", "repair", "admin", "s", null);
            runtime.status = new RuntimeManifestClient.Status("pending", List.of(east));
            assertEquals("", service.release(1).liveHealth().recoveryBuild());
            assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash, request));
            var west = new RuntimeManifestClient.Receipt("gw-west", "pending", evaluatorBuild, 2,
                    east.contentHash(), "credential_revoked", 1, east.releaseId());
            runtime.status = new RuntimeManifestClient.Status("pending", List.of(east, west));
            var live = service.release(1).liveHealth();
            assertEquals("", live.availableBuild());
            assertEquals(evaluatorBuild, live.recoveryBuild());
            assertEquals(2, service.confirmCandidate(hash, request).seq());
            registry.refresh();
            observed = RuntimeReceipt.from(registry.runtimeState(), "gw-east", evaluatorBuild,
                    active.searchProvider(), active.policy(), active.model());
            assertEquals("active", verifier.status().state());
            assertEquals(3, observed.sources().getFirst().revision());
            runtime.status = new RuntimeManifestClient.Status("active", List.of("gw-east", "gw-west").stream()
                    .map(id -> new RuntimeManifestClient.Receipt(id, "active", evaluatorBuild, 3,
                            observed.contentHash(), "", 2, observed.releaseId())).toList());
            assertEquals("active", service.refreshReceipts(2).status());
            assertTrue(store.revocationWatermarks().containsKey(ID));
            assertTrue(store.release(2).events().stream().anyMatch(e -> "credential_recovery".equals(e.type())));
        }
    }

    @Test void revokedPendingBuildNeedsNewEvidenceAndKeepsImmediateParent() throws Exception {
        pending();
        activate();
        connect(true);
        evaluatorBuild = "c".repeat(64);
        var active = service.activeManifest();
        try (var gateway = registry()) {
            gateway.refresh();
            observed = RuntimeReceipt.from(gateway.runtimeState(), "gw-east", evaluatorBuild,
                    active.searchProvider(), active.policy(), active.model());
            runtime.status = verifier.status();
            var build = service.confirmBuild(1, evaluatorBuild, "admin", "s");
            assertEquals(2, build.seq());
            gateway.refresh();
            service.revokeCredential(ID, "admin", "s");
            gateway.refresh();
            observed = RuntimeReceipt.from(gateway.runtimeState(), "gw-east", evaluatorBuild,
                    active.searchProvider(), active.policy(), active.model());
            assertEquals(2, observed.releaseSeq());
            runtime.installation = observed;
            var degraded = verifier.status();
            runtime.status = degraded;
            service.refreshReceipts(2);
            assertThrows(ResponseStatusException.class,
                    () -> service.recoverRelease(2, new RecoverRequest(true, "repair", "admin", "s")));
            service.rotateCredential(ID, new ConnectionInput(ID, 2, null, null, null, null,
                    "Authorization", "env:REPLACEMENT", null, true, List.of()), "admin", "s");
            assertEquals(evaluatorBuild, service.release(2).liveHealth().recoveryBuild());
            var request = new ConfirmRequest(true, "rotation", "repair", "admin", "s", null);
            var ordinary = candidate(WEATHER);
            assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(ordinary.candidate().candidateHash(), request));
            var view = candidate(WEATHER.replace("{", "{\"recoveryBuild\":\"" + evaluatorBuild + "\","));
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                    .standaloneSetup(new SkillPlatformController(service)).build();
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/api/admin/platform/candidates/{hash}", view.candidate().candidateHash()))
                    .andReturn().getResponse();
            assertEquals(200, response.getStatus());
            var dep = JSON.readTree(response.getContentAsByteArray()).path("candidate").path("dependency");
            assertEquals(1, view.candidate().baseReleaseSeq());
            assertEquals(2, dep.path("recoveryParentSeq").asLong());
            assertEquals(build.contentHash(), dep.path("recoveryParentHash").asText());
            assertEquals(build.releaseId(), dep.path("recoveryParentId").asText());
            var hash = view.candidate().candidateHash();
            assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash, request));
            runRegression(view, suite);
            runtime.status = new RuntimeManifestClient.Status("pending", List.of(degraded.instances().getFirst()));
            assertEquals("", service.release(2).liveHealth().recoveryBuild());
            assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash, request));
            var other = degraded.instances().getLast();
            var mixed = new RuntimeManifestClient.Receipt(other.instanceId(), "pending", BUILD, other.snapshotVersion(),
                    other.contentHash(), other.reason(), other.releaseSeq(), other.releaseId());
            runtime.status = new RuntimeManifestClient.Status("pending", List.of(degraded.instances().getFirst(), mixed));
            assertEquals("", service.release(2).liveHealth().recoveryBuild());
            assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash, request));
            assertEquals(2, store.latestReleaseSeq());
            runtime.status = degraded;
            var replacement = service.confirmCandidate(hash, request);
            assertEquals(3, replacement.seq());
            assertEquals(2L, replacement.parentSeq());
            assertEquals(build.contentHash(), replacement.baseHash());
            var audit = replacement.events().stream().filter(e -> "credential_recovery".equals(e.type()))
                    .findFirst().orElseThrow().data();
            assertEquals(active.contentHash(), audit.path("originalHash").textValue());
            assertEquals(1, audit.path("baseSeq").asLong());
            assertEquals(2, audit.path("parentSeq").asLong());
            assertEquals(3, service.confirmCandidate(hash, request).seq());
            assertThrows(ResponseStatusException.class, () -> service.retryRelease(2));
            assertEquals("superseded", store.release(2).status());
            assertNull(store.release(2).activatedAt());
            assertEquals(active, service.activeManifest());
            String frozen = store.setting("platform_release_meta_3", "");
            var corrupt = JSON.readTree(frozen);
            ((com.fasterxml.jackson.databind.node.ObjectNode) corrupt.path("replacementDependency"))
                    .put("recoveryParentSeq", 1);
            store.setSetting("platform_release_meta_3", corrupt.toString());
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
            store.setSetting("platform_release_meta_3", frozen);
            try (var db = legacy.connect();
                 var delete = db.prepareStatement("DELETE FROM platform_candidates WHERE candidate_hash=?")) {
                delete.setString(1, hash);
                assertEquals(1, delete.executeUpdate());
            }
            gateway.refresh();
            observed = RuntimeReceipt.from(gateway.runtimeState(), "gw-east", evaluatorBuild,
                    active.searchProvider(), active.policy(), active.model());
            assertEquals(3, observed.releaseSeq());
            assertEquals(3, observed.sources().getFirst().revision());
            runtime.status = verifier.status();
            assertEquals("active", service.refreshReceipts(3).status());
            assertEquals(3, service.activeManifest().releaseSeq());
            assertTrue(store.revocationWatermarks().containsKey(ID));
            assertEquals("active", verifier.status().state());
        }
    }

    private void pending() throws Exception {
        setupWeatherSkill();
        suite = suiteHash();
        confirm(candidate(WEATHER), "first");
        assertEquals("pending", store.release(1).status());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void revokeEvenWhenListFailsThenExplicitRotationNeverRestoresOldLeases(boolean http) throws Exception {
        pending();
        activate();
        connect(http);
        try (var registry = registry()) {
            registry.refresh();
            assertEquals("ok", registry.runtimeState().status());
            var provider = registry.requestTools("llm", List.of(), "");
            try (var old = provider.open(null, null, null, INPUT, null)) {
                old.executor().execute("maps_weather", "{}");
                assertEquals(1, calls.get());
                service.revokeCredential(ID, "admin", "s");
                service.revokeCredential(ID, "admin", "s");
                assertEquals(2, store.connection(ID).revision());
                assertTrue(client.fetchEnabled().isEmpty());
                assertTrue(client.fetchPlatformConfig().revokedConnections().contains(ID));
                listUnavailable = true;
                registry.refresh();
                assertEquals("unreachable", registry.runtimeState().status());
                assertThrows(McpToolException.class, () -> old.executor().execute("maps_weather", "{}"));
                try (var fresh = provider.open(null, null, null, INPUT, null)) {
                    assertThrows(McpToolException.class, () -> fresh.executor().execute("maps_weather", "{}"));
                }
                listUnavailable = false;
                registry.refresh();
                registry.refresh();
                var revoked = receipt(registry);
                assertEquals("revoked", revoked.lastRefreshStatus());
                assertTrue(revoked.sources().isEmpty());
                if (http) assertEquals("pending", verifier.status().state());
                assertThrows(McpToolException.class, () -> old.executor().execute("maps_weather", "{}"));
                try (var fresh = provider.open(null, null, null, INPUT, null)) {
                    assertThrows(McpToolException.class, () -> fresh.executor().execute("maps_weather", "{}"));
                }
                assertEquals(1, calls.get());
                var replacement = new ConnectionInput(ID, 2, null, null, null, null,
                        "Authorization", "env:REPLACEMENT", null, true, List.of());
                assertThrows(ResponseStatusException.class, () -> service.saveConnection(replacement));
                service.rotateCredential(ID, replacement, "admin", "s");
                assertTrue(client.fetchEnabled().isEmpty());
                assertFalse(service.createRollbackCandidate(1).candidate().blockers().isEmpty());
                var degraded = List.of("gw-east", "gw-west").stream().map(id ->
                        new RuntimeManifestClient.Receipt(id, "pending", BUILD, revoked.snapshotVersion(),
                                revoked.contentHash(), "credential_revoked", 1, revoked.releaseId())).toList();
                runtime.status = new RuntimeManifestClient.Status("pending", degraded);
                confirm(candidate(WEATHER), "replacement");
                registry.refresh();
                assertEquals("ok", receipt(registry).lastRefreshStatus());
                if (http) assertEquals("active", verifier.status().state());
                activate();
                assertEquals("env:REPLACEMENT", opened.getLast().authValue());
                assertEquals(3, opened.getLast().updatedAt());
                assertThrows(McpToolException.class, () -> old.executor().execute("maps_weather", "{}"));
                try (var fresh = provider.open(null, null, null, INPUT, null)) {
                    fresh.executor().execute("maps_weather", "{}");
                }
                assertEquals(2, calls.get());
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void draftDuringAckCannotLeakThroughRetryActivationOrRollback(boolean http) throws Exception {
        pending();
        connect(http);
        var approved = legacy.findById(ID);
        service.saveConnection(new ConnectionInput(ID, 1, "new", "draft", "llm", "https://draft.invalid/mcp",
                "Authorization", "env:DRAFT", null, true, List.of()));
        service.saveConnection(new ConnectionInput("unrelated", 0, "new", "draft", "chat", "https://other.invalid",
                "", "", "[]", true, List.of()));
        service.retryRelease(1);
        assertEquals(approved, legacy.findById(ID));
        activate();
        service.retryRelease(1);
        assertEquals(approved, legacy.findById(ID));
        assertNull(legacy.findById("unrelated"));
        try (var registry = registry()) {
            registry.refresh();
            assertEquals(1, opened.size());
            assertEquals(approved.mcpUrl(), opened.getFirst().mcpUrl());
            assertEquals(approved.authValue(), opened.getFirst().authValue());
            assertEquals(1, opened.getFirst().updatedAt());
            assertEquals(1, receipt(registry).sources().getFirst().revision());
            if (http) assertEquals("active", verifier.status().state());
            confirm(candidate(WEATHER), "second");
            registry.refresh();
            assertEquals(2, opened.getLast().updatedAt());
            activate();
            confirm(service.createRollbackCandidate(1), "rollback");
            registry.refresh();
            assertEquals(1, opened.getLast().updatedAt());
            assertEquals(approved.mcpUrl(), opened.getLast().mcpUrl());
            assertEquals("ok", receipt(registry).lastRefreshStatus());
            if (http) assertEquals("active", verifier.status().state());
            activate();
            assertEquals(approved, legacy.findById(ID));
        }
    }

    @Test void delayedAndTamperedHttpRowsFailBeforeOpeningAndNeverAck() throws Exception {
        pending();
        connect(true);
        var skills = new SkillService(legacy, notified::add, System::currentTimeMillis, runtime);
        var row = skills.list(true).getFirst();
        try (var registry = registry()) {
            registry.refresh();
            assertEquals("ok", receipt(registry).lastRefreshStatus());
            for (var bad : List.of(
                    new SkillResponse(ID, row.name(), row.description(), row.scope(), row.mcpUrl(), row.authHeader(),
                            row.authValue(), row.toolsJson(), true, 1, row.capabilities(), "delayed-release"),
                    new SkillResponse(ID, row.name(), row.description(), row.scope(), "https://draft.invalid",
                            row.authHeader(), row.authValue(), row.toolsJson(), true, 1, row.capabilities(), row.releaseId()))) {
                delayed = List.of(bad);
                registry.refresh();
                assertEquals("rejected", receipt(registry).lastRefreshStatus());
                assertEquals("pending", verifier.status().state());
                assertEquals(1, opened.size());
            }
            delayed = null;
            registry.refresh();
            assertEquals("ok", receipt(registry).lastRefreshStatus());
            assertEquals("active", verifier.status().state());
        }
    }

    @Test void revocationDuringAckAllowsRecoveryOnlyToACleanPredecessor() throws Exception {
        pending();
        connect(true);
        try (var registry = registry()) {
            registry.refresh();
            receipt(registry);
            assertEquals("active", verifier.status().state());
            service.revokeCredential(ID, "admin", "s");
            assertEquals("pending", verifier.status().state());
            registry.refresh();
            var revoked = receipt(registry);
            var actual = verifier.status().instances().getFirst();
            assertEquals("credential_revoked", actual.reason());
            var west = new RuntimeManifestClient.Receipt("gw-west", "pending", BUILD, revoked.snapshotVersion(),
                    revoked.contentHash(), actual.reason(), 1, revoked.releaseId());
            runtime.status = new RuntimeManifestClient.Status("pending", List.of(actual, west));
            assertEquals("partial", service.refreshReceipts(1).status());
            service.recoverRelease(1, new RecoverRequest(true, "撤销后回退", "admin", "s"));
            assertTrue(client.fetchEnabled().isEmpty());
            registry.refresh();
            assertEquals("ok", receipt(registry).lastRefreshStatus());
            assertEquals("active", verifier.status().state());
            activate();
            assertEquals(2, service.activeReleaseSeq());
            assertFalse(legacy.findById(ID).enabled());
        }
    }

    @Test void independentRevocationFencesHeldLeaseAcrossProjectionGapAndRepair() throws Exception {
        pending();
        activate();
        connect(true);
        try (var registry = registry()) {
            registry.refresh();
            receipt(registry);
            assertEquals("active", verifier.status().state());
            try (var held = registry.requestTools("llm", List.of(), "").open(null, null, null, INPUT, null)) {
                held.executor().execute("maps_weather", "{}");
                store.setSetting("platform_desired_release_seq", "0");
                assertNull(service.runtimePlatformConfig());
                assertThrows(java.io.IOException.class, client::fetchEnabled);
                assertEquals("unverified", verifier.status().state());
                assertThrows(ResponseStatusException.class, verifier::verified);
                service.revokeCredential(ID, "admin", "s");
                registry.refresh();
                assertEquals(Map.of(ID, 2L), registry.acknowledgedRevocations());
                nullBody = true;
                registry.refresh();
                assertEquals("rejected", registry.runtimeState().status());
                assertEquals(Map.of(ID, 2L), registry.acknowledgedRevocations());
                assertThrows(McpToolException.class, () -> held.executor().execute("maps_weather", "{}"));
                store.setSetting("platform_desired_release_seq", "1");
                assertTrue(client.fetchEnabled().isEmpty());
                registry.refresh();
                assertEquals("revoked", receipt(registry).lastRefreshStatus());
                assertThrows(McpToolException.class, () -> held.executor().execute("maps_weather", "{}"));
                assertEquals(1, calls.get());
            }
        }
    }

    @Test void pairedBackupCannotRestoreCredentialsAcrossRestart() throws Exception {
        pending();
        activate();
        connect(true);
        var live = client;
        var oldFeed = live.fetchPlatformConfig();
        var oldList = live.fetchEnabled();
        var replay = new java.util.concurrent.atomic.AtomicBoolean();
        client = new SkillPlatformClient("http://127.0.0.1", "local-only", dir.resolve("gateway.json")) {
            @Override public PlatformConfig fetchPlatformConfig() {
                return replay.get() ? oldFeed : live.fetchPlatformConfig();
            }
            @Override public List<SkillConfig> fetchEnabled() throws java.io.IOException {
                return replay.get() ? oldList : live.fetchEnabled();
            }
            @Override public Map<String, Long> fetchRevocations() throws java.io.IOException {
                return replay.get() ? Map.of() : live.fetchRevocations();
            }
        };
        try (var hot = registry()) {
            hot.refresh();
            assertEquals("ok", hot.runtimeState().status());
            service.revokeCredential(ID, "admin", "s");
            hot.refresh();
            replay.set(true);
            hot.refresh();
            assertEquals("rejected", hot.runtimeState().status());
            assertTrue(hot.revokedConnections().contains(ID));
        }
        try (var cold = registry()) {
            cold.refresh();
            assertEquals("rejected", cold.runtimeState().status());
            assertTrue(cold.revokedConnections().contains(ID));
            assertEquals(1, opened.size());
            assertEquals(0, calls.get());
            replay.set(false);
            cold.refresh();
            assertEquals("revoked", cold.runtimeState().status());
        }
    }

    @Test void disableFailureRollsBackAndCanBeRetried() throws Exception {
        pending();
        notified.clear();
        try (var db = legacy.connect(); var st = db.createStatement()) {
            st.execute("CREATE TRIGGER fail_disable BEFORE UPDATE OF enabled ON skills "
                    + "BEGIN SELECT RAISE(ABORT, 'failure'); END");
            assertThrows(IllegalStateException.class, () -> service.revokeCredential(ID, "admin", "s"));
            assertFalse(store.connection(ID).revoked());
            assertTrue(store.revocationWatermarks().isEmpty());
            assertTrue(legacy.findById(ID).enabled());
            assertTrue(notified.isEmpty());
            st.execute("DROP TRIGGER fail_disable");
        }
        service.revokeCredential(ID, "admin", "s");
        assertFalse(legacy.findById(ID).enabled());
        assertEquals(List.of("platform"), notified);
        assertThrows(ResponseStatusException.class, this::activate);
        assertEquals(0, service.activeReleaseSeq());
    }

    @ParameterizedTest @ValueSource(strings = {"mcpUrl", "toolsJson"})
    void alteredHistoryCannotOpenAnySessionOnHotOrColdGateway(String field) throws Exception {
        pending();
        activate();
        connect(true);
        try (var hot = registry()) {
            hot.refresh();
            assertEquals(1, opened.size());
            try (var db = legacy.connect(); var st = db.prepareStatement(
                    "UPDATE platform_connection_revisions SET body=json_set(body,?,?) WHERE revision=1 AND id=?")) {
                st.setString(1, "$." + field);
                st.setString(2, field.equals("mcpUrl") ? "https://example.invalid/placeholder" : "[]");
                st.setString(3, ID);
                assertEquals(1, st.executeUpdate());
            }
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
            hot.refresh();
            assertEquals("rejected", hot.runtimeState().status());
            assertEquals(1, opened.size());
        }
        try (var cold = registry()) {
            cold.refresh();
            assertEquals("rejected", cold.runtimeState().status());
            assertEquals(1, opened.size());
        }
    }

    @Test void queryCredentialCanRotateWithoutCarryingOldSecret() {
        setupWeatherSkill();
        assertEquals("https://mcp.amap.com/mcp?****", service.connections().stream()
                .filter(c -> ID.equals(c.id())).findFirst().orElseThrow().mcpUrl());
        service.revokeCredential(ID, "admin", "s");
        assertEquals("https://mcp.amap.com/mcp", store.connection(ID).mcpUrl());
        for (String url : List.of("https://other.invalid/mcp?name=t%65st", "https://user:test@other.invalid/")) {
            var old = new ConnectionInput(ID, 2, null, null, null, url, "Authorization", "env:NEXT", null, true, null);
            assertThrows(ResponseStatusException.class, () -> service.rotateCredential(ID, old, "admin", "s"));
        }
        var moved = new ConnectionInput(ID, 2, null, null, null, null, "Authorization", "test", null, true, null);
        assertThrows(ResponseStatusException.class, () -> service.rotateCredential(ID, moved, "admin", "s"));
        var replacement = new ConnectionInput(ID, 2, null, null, null, null, "query:key", "env:NEXT", null, true, null);
        var view = service.rotateCredential(ID, replacement, "admin", "s");
        assertEquals("****", view.authValue());
        assertEquals("https://mcp.amap.com/mcp", view.mcpUrl());
        var edited = new ConnectionInput(ID, 3, null, null, null, "https://new.invalid/?renamed=t%65st",
                "x-header", "env:OTHER", null, true, null);
        assertThrows(ResponseStatusException.class, () -> service.saveConnection(edited));
    }

    @Test void upgradingManagerAndGatewayRequiresIndependentAgreement() throws Exception {
        pending();
        activate();
        connect(true);
        var publication = service.desiredManifest();
        var key = "platform_connection_pins_1_" + publication.releaseId();
        try (var db = legacy.connect(); var st = db.createStatement()) {
            st.executeUpdate("DELETE FROM settings WHERE key LIKE 'platform_connection_pins_%'"
                    + " OR key LIKE 'platform_pinned_revision_%'");
            for (String table : List.of("platform_connections", "platform_connection_revisions"))
                st.executeUpdate("UPDATE " + table + " SET body=json_set(body,'$.credentialVersion','"
                        + RuntimeManifest.sha256("\u0000") + "') WHERE id='amap-maps'");
            st.executeUpdate("UPDATE platform_connection_revisions SET body=json_set(body,'$.toolsJson','[]')");
            var history = new ConnectionPinWriter(store);
            var manifests = new PlatformManifests(store, runtime);
            assertThrows(ResponseStatusException.class, () -> history.upgrade(manifests));
            assertNull(store.setting(key, null));
            st.executeUpdate("UPDATE platform_connection_revisions SET body=(SELECT body FROM platform_connections"
                    + " WHERE id=platform_connection_revisions.id)");
            history.upgrade(manifests);
            assertNotNull(store.setting(key, null));
            var path = dir.resolve("gateway.json");
            JSON.writeValue(path.toFile(), Map.of("sequence", 1, "releaseId", publication.releaseId(),
                    "hash", publication.contentHash(), "revokedThrough", Map.of()));
            try (var cold = registry()) {
                cold.refresh();
                assertEquals("ok", cold.runtimeState().status());
                assertEquals(1, opened.size());
                var disk = JSON.readTree(path.toFile());
                assertFalse(disk.path("legacy").asBoolean(true));
                assertTrue(disk.path("bindings").has(ID));
                assertFalse(disk.toString().contains("key=test"));
            }
            st.executeUpdate("DELETE FROM settings WHERE key='" + key + "'");
            history.upgrade(manifests);
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
        }
    }
}
