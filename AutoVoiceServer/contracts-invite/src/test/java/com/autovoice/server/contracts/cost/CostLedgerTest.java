package com.autovoice.server.contracts.cost;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CostLedgerTest {
    @Test void summaryRetainsNoCallerCollections() {
        var alerts = new java.util.ArrayList<String>();
        var summary = new com.autovoice.server.contracts.cost.CostLedger.Summary(
                "today", 1, 0, 0, null, null, 0, false, null, null, null, alerts);
        alerts.add("late");
        assertTrue(summary.alerts().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> summary.services().clear());
    }

    @Test void administrativeAndReadViewsCannotSettle(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        assertTrue(compiles(dir, "admin.members(); active.test(id); devices.active(id); ledger.costs();"));
        assertFalse(compiles(dir, "ledger.revoke(\"device\");"));
        assertFalse(compiles(dir, "devices.revoke(\"device\");"));
        assertFalse(compiles(dir, "devices.settle(\"x\", null);"));
        assertFalse(compiles(dir, "admin.settle(\"x\", null);"));
        assertFalse(compiles(dir, "active.settle(\"x\", null);"));
        assertFalse(compiles(dir, "active.revoke(\"device\");"));
    }

    private boolean compiles(java.nio.file.Path dir, String body) throws Exception {
        var source = dir.resolve("Probe.java");
        java.nio.file.Files.writeString(source, """
                import com.autovoice.server.contracts.cost.DeviceIdentity;
                import com.autovoice.server.contracts.invite.InviteStore;
                import com.autovoice.server.contracts.invite.DeviceAccess;
                import com.autovoice.server.contracts.cost.CostLedger;
                class Probe {
                    void consume(InviteStore admin, java.util.function.Predicate<DeviceIdentity> active,
                                 DeviceAccess devices, CostLedger ledger, DeviceIdentity id) { %s }
                }
                """.formatted(body));
        var cp = java.nio.file.Path.of(CostLedger.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var diagnostics = new java.io.ByteArrayOutputStream();
        int result = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, diagnostics,
                "-proc:none", "-XDrawDiagnostics", "-classpath", cp.toString(), source.toString());
        if (result != 0) assertTrue(diagnostics.toString().contains("compiler.err.cant.resolve"),
                diagnostics.toString());
        return result == 0;
    }
}
