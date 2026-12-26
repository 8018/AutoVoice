package com.autovoice.server.skillmcp;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PlatformReleaseIdentityTest {
    private static PlatformConfig cfg(long seq, String id, String parent, List<String> bases) {
        return new PlatformConfig(id, seq, "a".repeat(64), parent, bases, "", "",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
    }

    @Test void rejectForeignIdForSameSeqAndHash() {
        var a = cfg(1, "one", "", List.of("a".repeat(64)));
        var b = cfg(1, "foreign", "", a.acceptedFromHashes());
        assertThrows(IllegalArgumentException.class, () -> PlatformManifestValidator.validateReleaseTransition(a, b));
    }

    @Test void rejectWrongParent() {
        var a = cfg(1, "one", "", List.of("a".repeat(64)));
        var b = cfg(2, "two", "foreign", a.acceptedFromHashes());
        assertThrows(IllegalArgumentException.class, () -> PlatformManifestValidator.validateReleaseTransition(a, b));
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreignId", "wrongParent", "changedPrompt", "changedChat", "missingBase"})
    void registryKeepsPublishedSnapshotOnConflict(String reason) {
        var initial = cfg(1, "one", "", List.of("a".repeat(64)));
        var ref = new AtomicReference<>(initial);
        var client = new SkillPlatformClient("", "") {
            @Override public List<SkillConfig> fetchEnabled() { return List.of(); }
            @Override public PlatformConfig fetchPlatformConfig() { return ref.get(); }
        };
        try (var registry = new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                60_000, 5_000, (c, t) -> fail("No MCP connections expected"))) {
            registry.refresh();
            assertEquals(initial, registry.platformConfig());
            var old = registry.currentSnapshot();
            ref.set(switch (reason) {
                case "foreignId" -> cfg(1, "foreign", "", initial.acceptedFromHashes());
                case "wrongParent" -> cfg(2, "two", "other", initial.acceptedFromHashes());
                case "missingBase" -> cfg(2, "two", "one", List.of());
                default -> new PlatformConfig("one", 1, initial.contentHash(), "", initial.acceptedFromHashes(),
                        reason.equals("changedPrompt") ? "changed" : "", reason.equals("changedChat") ? "changed" : "",
                        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
            });
            registry.refresh();
            assertNotEquals(ref.get(), registry.platformConfig(), "registry installed conflicting " + reason);
            assertSame(old, registry.currentSnapshot());
            assertEquals("rejected", registry.runtimeState().status());
        }
    }

    @Test void directRecoveryAndOfflineCatchUpRequireAnAcceptedBase() {
      var hash = "a".repeat(64);
      var failed = "b".repeat(64);
      var a = cfg(1, "one", "", List.of(hash));
      var b = new PlatformConfig("two", 2, failed, "one", List.of(hash, failed), "", "",
              List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
      var restored = cfg(3, "restored", "two", List.of(failed, hash));
      PlatformManifestValidator.validateReleaseTransition(a, b);
      PlatformManifestValidator.validateReleaseTransition(b, restored);
      PlatformManifestValidator.validateReleaseTransition(a, restored);
      for (var denied : List.of(cfg(3, "restored", "two", List.of(failed)),
              cfg(2, "two", "one", List.of()), cfg(3, "restored", "one", List.of(hash)),
              cfg(2, "one", "one", List.of(hash)), cfg(2, "two", "", List.of(hash))))
          assertThrows(IllegalArgumentException.class, () -> PlatformManifestValidator.validateReleaseTransition(a, denied));
    }

    @Test void revocationAndUnrelatedDraftMetadataAreLiveButLineageIsImmutable() {
      var hash = "a".repeat(64);
      var published = cfg(2, "two", "one", List.of(hash));
      var revoked = new PlatformConfig("two", 2, hash, "one", List.of(hash), "", "",
              List.of(), List.of(), List.of(), List.of(), List.of(), List.of("emergency"), Map.of(), Map.of("draft", 2L));
      PlatformManifestValidator.validateReleaseTransition(published, revoked);
      for (var conflict : List.of(cfg(2, "two", "foreign", List.of(hash)), cfg(2, "two", "one", List.of())))
          assertThrows(IllegalArgumentException.class, () -> PlatformManifestValidator.validateReleaseTransition(published, conflict));
    }
}
