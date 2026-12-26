package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.StudioStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Independent clients, checkpoints, sessions and receipts. Only upstream tool execution is replayed. */
class ReleaseReplacementTest extends SkillPlatformReleaseFixture {
    private static final String ID = "amap-maps";
    private static final String WEATHER = "{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}";
    private static final String RECOVERY = WEATHER.replace("{", "{\"recoveryBuild\":\"" + BUILD + "\",");
    private static final String EAST = "gw-east", WEST = "gw-west";
    private HttpServer server;
    private String url, suite;
    private volatile RuntimeManifest east, west;
    private RuntimeManifestClient verifier;

    @AfterEach void closeServer() { if (server != null) server.stop(0); }

    private void connect() throws Exception {
        var skills = new SkillService(legacy, notified::add, System::currentTimeMillis, runtime);
        var feed = new SkillPlatformRuntimeController(service);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", ex -> {
            try (ex) {
                if (!"local-only".equals(ex.getRequestHeaders().getFirst(SkillPlatformClient.SERVICE_TOKEN_HEADER))) {
                    ex.sendResponseHeaders(401, -1);
                    return;
                }
                Object result = switch (ex.getRequestURI().toString()) {
                    case "/api/skills?enabled=true" -> skills.list(true);
                    case "/api/skills/runtime/revocations" -> feed.revocations().getBody();
                    case "/api/skills/platform-config" -> {
                        var response = feed.platformConfig();
                        ex.getResponseHeaders().putAll(response.getHeaders());
                        yield response.getBody();
                    }
                    case "/api/west/api/internal/skills/runtime" -> west;
                    case "/api/internal/skills/runtime" -> east;
                    default -> null;
                };
                if (result == null) {
                    ex.sendResponseHeaders(503, -1);
                    return;
                }
                var body = JSON.writeValueAsBytes(result);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        verifier = new RuntimeManifestClient(legacy, "local-only", Map.of(EAST, url, WEST, url + "/api/west"));
    }

    private McpSkillRegistry registry(String id) {
        var client = new SkillPlatformClient(url, "local-only", dir.resolve(id + ".json"));
        return new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                new ChatSystemPromptStore(), 60000, 5000, (cfg, timeout) -> {
                    var tool = service.desiredManifest().sources().getFirst().tools().getFirst();
                    return McpToolSession.replay(cfg, Map.of(tool.name(), tool), (name, args) -> "{}");
                }, List.of(new NavigationCapability(null, NavigationSearchPolicy.DEFAULT)));
    }

    private void sync(McpSkillRegistry registry, String id) {
        registry.refresh();
        var m = service.desiredManifest();
        var receipt = RuntimeReceipt.from(registry.runtimeState(), id, BUILD, m.searchProvider(), m.policy(), m.model());
        assertEquals(m.releaseSeq(), receipt.releaseSeq());
        if (id.equals(EAST)) east = receipt;
        else west = receipt;
        runtime.status = verifier.status();
    }

    private static ConfirmRequest request(String key) {
        return new ConfirmRequest(true, key, key, "admin", "s", List.of(EAST, WEST));
    }

    private String evaluate(String changes) throws Exception {
        var view = candidate(changes);
        runRegression(view, suite);
        var hash = view.candidate().candidateHash();
        assertTrue(service.readiness(hash).ready());
        return hash;
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void repeatedRevocationBeforeActivation(boolean eastFirst) throws Exception {
        setupWeatherSkill();
        suite = suiteHash();
        service.confirmCandidate(evaluate(WEATHER), request("first"));
        connect();
        String first = eastFirst ? EAST : WEST, second = eastFirst ? WEST : EAST;
        try (var a = registry(first); var b = registry(second)) {
            sync(a, first);
            sync(b, second);
            assertEquals("active", service.refreshReceipts(1).status());
            var baseline = service.activeManifest();
            service.saveConnection(new ConnectionInput(ID, 1, "second", "new", null, "https://example.invalid/mcp",
                    "Authorization", "env:SECOND", null, true, List.of()));
            service.confirmCandidate(evaluate(WEATHER), request("second"));
            for (int seq = 2; seq <= 3; seq++) {
                long parent = seq;
                sync(a, first);
                assertEquals("partial", service.refreshReceipts(seq).status());
                service.revokeCredential(ID, "admin", "s");
                sync(a, first);
                assertEquals("", service.release(seq).liveHealth().recoveryBuild());
                sync(b, second);
                runtime.installation = east;
                assertEquals("pending", runtime.status.state());
                assertTrue(runtime.status.instances().stream().allMatch(r -> "credential_revoked".equals(r.reason())));
                var before = service.refreshReceipts(seq);
                assertThrows(ResponseStatusException.class, () -> service.recoverRelease(parent,
                        new RecoverRequest(true, "repair", "admin", "s")));
                service.rotateCredential(ID, new ConnectionInput(ID, seq * 2 - 1, null, null, null, null,
                        "Authorization", "env:ROTATED_" + seq, null, true, List.of()), "admin", "s");
                assertEquals(BUILD, service.release(seq).liveHealth().recoveryBuild());
                var req = request("replace-" + seq);
                var hash = evaluate(RECOVERY);
                var offline = west;
                west = null;
                runtime.status = verifier.status();
                assertEquals("", service.release(seq).liveHealth().recoveryBuild());
                assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash, req));
                west = offline;
                runtime.status = verifier.status();
                assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash,
                        new ConfirmRequest(true, "missing", "missing", "admin", "s", List.of(EAST))));
                if (seq == 2 && eastFirst) {
                    // Invalidate the evaluated batch during the external receipt wait.
                    var task = service.readiness(hash).taskId();
                    var gate = new FakeRuntime(legacy) {
                        @Override public Status status() {
                            assertThrows(IllegalStateException.class, legacy::requireTransaction);
                            service.cancelTask(task);
                            return runtime.status;
                        }
                    };
                    try (var concurrent = new SkillPlatformService(legacy, store, config, gate, evaluations, notified::add)) {
                        assertThrows(ResponseStatusException.class, () -> concurrent.confirmCandidate(hash, req));
                    }
                    assertEquals(before.targets(), store.release(parent).targets());
                    assertNull(store.releaseByIdempotency(req.idempotencyKey()));
                    assertFalse(service.readiness(hash).ready());
                    assertEquals(hash, evaluate(RECOVERY));
                }
                var replacement = service.confirmCandidate(hash, req);
                assertEquals(seq + 1, replacement.seq());
                assertEquals(parent, replacement.parentSeq());
                assertEquals(before.contentHash(), replacement.baseHash());
                assertEquals(replacement.seq(), service.confirmCandidate(hash, req).seq());
                assertEquals("superseded", store.release(seq).status());
                assertEquals(before.targets(), store.release(seq).targets());
                assertNull(store.release(seq).activatedAt());
                assertEquals(baseline, service.activeManifest());
                assertThrows(ResponseStatusException.class, () -> service.retryRelease(parent));
                assertThrows(ResponseStatusException.class, () -> service.createRollbackCandidate(1));
            }
            var frozen = store.setting("platform_release_meta_3", "");
            store.setSetting("platform_release_meta_3", "{}");
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
            store.setSetting("platform_release_meta_3", frozen);
            sync(b, second);
            assertEquals("partial", service.refreshReceipts(4).status());
            sync(a, first);
            assertEquals("active", service.refreshReceipts(4).status());
            assertEquals(4, service.activeReleaseSeq());
            assertEquals(6, east.sources().getFirst().revision());
            assertEquals(east.sources(), west.sources());
            assertEquals("active", verifier.status().state());
            assertFalse(service.createRollbackCandidate(1).candidate().blockers().isEmpty());
            try (var db = legacy.connect(); var sql = db.createStatement()) {
                assertEquals(1, sql.executeUpdate("DELETE FROM platform_release_events " +
                        "WHERE release_seq=2 AND type='superseded'"));
            }
            assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
            assertThrows(ResponseStatusException.class, () -> service.retryRelease(4));
        }
    }
}
