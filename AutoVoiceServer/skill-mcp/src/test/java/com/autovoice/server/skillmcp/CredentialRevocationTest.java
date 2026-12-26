package com.autovoice.server.skillmcp;

import static org.junit.jupiter.api.Assertions.*;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CredentialRevocationTest {
    private static final String HASH = "a".repeat(64);
    private static final SkillConfig A = row("alpha", "llm", 1);
    private static final SkillConfig B = row("beta", "chat", 1);
    private static SkillConfig row(String id, String scope, long revision) {
        return new SkillConfig(id, id, "", scope, "https://unused.invalid", "", "", "[]",
                true, revision, List.of());
    }

    private static FunctionTool tool(SkillConfig c) {
        return new FunctionTool(c.id() + "_tool", c.id(), "{}");
    }

    private static RuntimeManifest.Source source(SkillConfig c) {
        return new RuntimeManifest.Source(c.id(), c.updatedAt(), c.scope(), List.of(), List.of(tool(c)), true);
    }

    private static PlatformConfig feed(boolean revoked) {
        return new PlatformConfig("first", 1, HASH, "", List.of(HASH), "", "",
                List.of(source(A)), List.of(source(B)), List.of(), List.of(), List.of(),
                revoked ? List.of(A.id()) : List.of(), Map.of(), Map.of(A.id(), 1L, B.id(), 1L),
                revoked ? Map.of(A.id(), 2L) : Map.of(), Map.of());
    }

    private static final class Client extends SkillPlatformClient {
        PlatformConfig platform = feed(false);
        List<SkillConfig> rows = List.of(A, B);
        Client() { super("", ""); }
        @Override public PlatformConfig fetchPlatformConfig() { return platform; }
        @Override public List<SkillConfig> fetchEnabled() { return rows; }
    }

    private final Client client = new Client();
    private final AtomicInteger opens = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private boolean swapSession;

    private McpSkillRegistry registry() {
        return new McpSkillRegistry(client, new DirectToolInjector(), new SystemPromptStore(),
                60000, 5000, (config, timeout) -> {
                    opens.incrementAndGet();
                    var actual = swapSession ? row(config.id(), config.scope(), 9) : config;
                    return McpToolSession.replay(actual, Map.of(tool(config).name(), tool(config)), (name, args) -> {
                        calls.incrementAndGet();
                        return "{}";
                    });
                });
    }

    @Test void rejectedRefreshAndDelayedReplayCannotClearDenialOrDisableHealthyChat() {
        try (var registry = registry()) {
            registry.refresh();
            var first = registry.currentSnapshot();
            assertEquals("ok", registry.runtimeState().status());
            try (var lease = registry.lease()) {
                var retained = first.sessions().get(A.id());
                client.platform = feed(true);
                registry.refresh(); // old list, new tombstone
                assertSame(first, registry.currentSnapshot());
                assertEquals("rejected", registry.runtimeState().status());
                assertThrows(McpToolException.class, () -> registry.callTool("alpha_tool", "{}"));
                client.platform = feed(false);
                registry.refresh(); // old list and old feed replayed
                assertEquals(2, opens.get());
                assertThrows(McpToolException.class, () -> retained.callTool("alpha_tool", "{}"));
                client.platform = feed(true);
                client.rows = List.of(B);
                registry.refresh();
                assertEquals("revoked", registry.runtimeState().status());
                assertEquals(List.of(source(B)), registry.runtimeState().chatSources());
                assertEquals("{}", registry.callTool("chat", "beta_tool", "{}"));
                assertThrows(McpToolException.class, () -> retained.callTool("alpha_tool", "{}"));
                assertEquals(1, calls.get());
            }
        }
    }

    @Test void lastGateCoversReplaysEvenWhenRevokedDuringStageAdmission() {
        try (var registry = registry()) {
            registry.refresh();
            var retained = registry.currentSnapshot().sessions().get(A.id());
            assertThrows(McpToolException.class, () -> retained.callTool("alpha_tool", "{}", () -> {
                registry.revokeCredential(A.id());
                return true;
            }));
            registry.refresh();
            assertThrows(McpToolException.class, () -> registry.callTool("alpha_tool", "{}"));
            assertEquals(0, calls.get());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"duplicate", "scope", "revision", "chat", "unknown", "missing"})
    void validateWholeViewBeforeContactingAnyEndpoint(String mismatch) {
        client.rows = switch (mismatch) {
            case "duplicate" -> List.of(A, B, B);
            case "scope" -> List.of(A, row(B.id(), "llm", 1));
            case "revision" -> List.of(row(A.id(), "llm", 2), B);
            case "chat" -> List.of(A, row(B.id(), "chat", 2));
            case "unknown" -> List.of(A, B, row("draft", "llm", 1));
            default -> List.of(A);
        };
        try (var registry = registry()) {
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertEquals(0, opens.get());
        }
    }

    @Test void sessionFactoryCannotAttestAConnectionItNeverInstalled() {
        swapSession = true;
        try (var registry = registry()) {
            registry.refresh();
            assertEquals("rejected", registry.runtimeState().status());
            assertEquals(0, registry.runtimeState().version());
            assertTrue(registry.runtimeState().sources().isEmpty());
        }
    }

    @Test void missingParentBlocksCatalogueInstallationButNotTrustedRevocation() {
        try (var registry = registry()) {
            registry.refresh();
            var first = registry.currentSnapshot();
            try (var lease = registry.lease()) {
                var retained = first.sessions().get(A.id());
                client.platform = new PlatformConfig("third", 3, "c".repeat(64), "second",
                        List.of("b".repeat(64)), "", "", List.of(source(A)), List.of(source(B)),
                        List.of(), List.of(), List.of(), List.of(A.id()), Map.of(),
                        Map.of(A.id(), 1L, B.id(), 1L), Map.of(A.id(), 2L), Map.of());
                registry.refresh();
                assertSame(first, registry.currentSnapshot());
                assertEquals("rejected", registry.runtimeState().status());
                assertThrows(McpToolException.class, () -> retained.callTool("alpha_tool", "{}"));
                assertThrows(McpToolException.class, () -> registry.callTool("alpha_tool", "{}"));
                assertEquals(0, calls.get());
                assertEquals("{}", registry.callTool("chat", "beta_tool", "{}"));
            }
        }
    }
}
