package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformApi.*;
import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ReleaseEvidenceIntegrityTest extends SkillPlatformReleaseFixture {
    private void pending() throws Exception {
        setupWeatherSkill();
        service.savePrompt("business", "reviewed", service.promptState("business").latestRevision(), "admin");
        var view = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"],\"prompts\":[\"business\"]}");
        runRegression(view, suiteHash());
        service.confirmCandidate(view.candidate().candidateHash(), new ConfirmRequest(true, "new", "key", "admin", "s", null));
        assertEquals("pending", store.release(1).status());
    }

    private void receipts(RuntimeManifest actual, String reason) {
        var state = reason.isEmpty() ? "active" : "pending";
        runtime.status = new RuntimeManifestClient.Status(state, runtime.instanceIds().stream()
                .map(id -> new RuntimeManifestClient.Receipt(id, state, actual.buildSha(), 2, actual.contentHash(),
                        reason, actual.releaseSeq(), actual.releaseId())).toList());
    }

    @Test void promptOnlyTearIsDiagnosedReadOnlyAndRepairedWithoutTouchingDrafts() throws Exception {
        pending();
        receipts(service.desiredManifest(), "");
        service.refreshReceipts(1);
        service.savePrompt("business", "draft", service.promptState("business").latestRevision(), "admin");
        service.savePrompt("chat", "chat draft", service.promptState("chat").latestRevision(), "admin");
        var keys = List.of("studio_prompt", "system_prompt", "chat_system_prompt", "platform_business_prompt", "platform_chat_prompt",
                "platform_business_prompt_raw", "platform_chat_prompt_raw", "platform_business_active_revision",
                "platform_chat_active_revision");
        var original = new LinkedHashMap<String, String>();
        for (String key : keys) {
            original.put(key, store.setting(key, null));
            store.setSetting(key, "torn");
        }
        var before = store.release(1);
        assertEquals("reviewed", service.runtimePlatformConfig().businessPrompt());
        assertEquals("prompt_projection_inconsistent", service.release(1).liveHealth().feedBlocker());
        keys.forEach(key -> assertEquals("torn", store.setting(key, "")));
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER fail_repair BEFORE INSERT ON settings " +
                    "WHEN NEW.key='chat_system_prompt' BEGIN SELECT RAISE(ABORT,'probe'); END");
            assertThrows(IllegalStateException.class, () -> service.retryRelease(1));
            keys.forEach(key -> assertEquals("torn", store.setting(key, "")));
            sql.execute("DROP TRIGGER fail_repair");
        }
        assertEquals("", service.retryRelease(1).liveHealth().feedBlocker());
        original.forEach((key, value) -> assertEquals(value, store.setting(key, null), key));
        assertEquals("draft", service.promptState("business").candidate().value());
        assertEquals("chat draft", service.promptState("chat").candidate().value());
        assertEquals(before, store.release(1));
    }

    private void blocked(long seq) {
        receipts(service.desiredManifest(), "");
        var before = store.release(seq);
        var sent = List.copyOf(notified);
        assertEquals("command_evidence_missing", service.release(seq).liveHealth().feedBlocker());
        assertThrows(ResponseStatusException.class, service::runtimePlatformConfig);
        assertThrows(ResponseStatusException.class, () -> service.refreshReceipts(seq));
        assertThrows(ResponseStatusException.class, () -> service.retryRelease(seq));
        assertEquals(before, store.release(seq));
        assertEquals(sent, notified);
    }

    private void remove(long seq, String type) throws Exception {
        try (var db = legacy.connect(); var sql = db.prepareStatement(
                "DELETE FROM platform_release_events WHERE release_seq=? AND type=?")) {
            sql.setLong(1, seq);
            sql.setString(2, type);
            assertTrue(sql.executeUpdate() > 0);
        }
    }

    @Test void evaluationCannotAuthorizeAnAddressChangedInPlace() throws Exception {
        setupWeatherSkill();
        var view = candidate("{\"connections\":[\"amap-maps\"],\"skills\":[\"umbrella\"]}");
        runRegression(view, suiteHash());
        var hash = view.candidate().candidateHash();
        assertTrue(service.readiness(hash).ready());
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE platform_connection_revisions SET body=" +
                    "json_set(body, '$.mcpUrl', 'https://example.invalid/other') WHERE id='amap-maps' AND revision=1"));
        }
        assertThrows(ResponseStatusException.class, () -> service.confirmCandidate(hash,
                new ConfirmRequest(true, "changed", "changed", "admin", "s", null)));
        assertEquals(0, store.latestReleaseSeq());
        assertNull(store.releaseByIdempotency("changed"));
    }

    @Test void membershipDoesNotProveOrdinaryConfirmation() throws Exception {
        pending();
        var row = store.release(1);
        var command = ReleaseCommandEvidence.events(row, "confirmed").getFirst();
        var frozen = store.setting("platform_release_meta_1", "");
        var meta = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(frozen);
        meta.remove("confirmationV1");
        store.setSetting("platform_release_meta_1", meta.toString());
        blocked(1);
        store.setSetting("platform_release_meta_1", frozen);
        store.addReleaseEvent(1L, "confirmed", command.actor(), command.sessionId(), command.reason(), command.data());
        blocked(1);
        remove(1, "confirmed");
        blocked(1);
        var bad = ((com.fasterxml.jackson.databind.node.ObjectNode) command.data().deepCopy()).put("afterHash", "other");
        store.addReleaseEvent(1L, "confirmed", command.actor(), command.sessionId(), command.reason(), bad);
        blocked(1);
        remove(1, "confirmed");
        try (var db = legacy.connect(); var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE platform_releases SET confirmed_at=NULL");
        }
        blocked(1);
        store.addReleaseEvent(1L, "confirmed", command.actor(), command.sessionId(), command.reason(), command.data());
        blocked(1);
        assertEquals(0, service.activeReleaseSeq());
    }

    @Test void buildCommandRequiredEvenWithCorrectTargetsAndTimestamp() throws Exception {
        pending();
        var manifest = service.desiredManifest();
        receipts(manifest, "");
        service.refreshReceipts(1);
        var build = "C".repeat(40);
        receipts(ReleaseBuildEvidence.onBuild(manifest, build, service.promptForManifest(manifest, "business"),
                service.promptForManifest(manifest, "chat")), "candidate_digest_changed");
        service.confirmBuild(1, build, "admin", "s");
        remove(2, "build_confirmed");
        blocked(2);
        assertEquals(1, service.activeReleaseSeq());
    }

    @Test void recoveryCommandRequiredEvenWithCorrectRollbackPointer() throws Exception {
        pending();
        runtime.status = new RuntimeManifestClient.Status("unverified", List.of());
        service.refreshReceipts(1);
        receipts(service.desiredManifest(), "");
        service.recoverRelease(1, new RecoverRequest(true, "restore", "admin", "s"));
        remove(2, "recovery_requested");
        blocked(2);
        assertEquals(0, service.activeReleaseSeq());
    }
}
