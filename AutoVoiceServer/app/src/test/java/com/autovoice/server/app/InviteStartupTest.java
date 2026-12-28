package com.autovoice.server.app;

import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.cost.DeviceIdentity;

import com.autovoice.server.app.AppConfig.AutovoiceProperties.Gateway;
import com.autovoice.server.contracts.invite.*;
import com.autovoice.server.telemetry.TelemetryProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class InviteStartupTest {
    @TempDir Path dir;
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(InviteConfiguration.class)
            .withBean(Gateway.class, () -> new Gateway(true, "{}", 32))
            .withBean(TelemetryProperties.class, () ->
                    new TelemetryProperties(true, "db", "audio", 7, "", "dashboard"));

    @Test void existingDeveloperCanResumeAfterHittingQuotaWithoutChangingOtherMembers() {
        var configured = runner.withPropertyValues("autovoice.invite.enabled=true",
                "autovoice.invite.public-origin=https://example.org",
                "autovoice.invite.service-token=" + UUID.randomUUID(),
                "autovoice.invite.db-path=" + dir.resolve("invite.db"),
                "autovoice.invite.member-voice-millis=900000", "autovoice.invite.member-model-units=100",
                "autovoice.invite.site-voice-millis=3600000", "autovoice.invite.site-model-units=400");
        var owner = new java.util.concurrent.atomic.AtomicReference<DeviceIdentity>();
        configured.run(c -> {
            var store = c.getBean(InviteStore.class);
            var devices = c.getBean(DeviceAccess.class);
            var ledger = c.getBean(CostLedger.class);
            assertSame(store, devices);
            assertSame(store, ledger);
            owner.set(devices.activate(store.create("test").code(), "install", "key", ""));
            assertTrue(ledger.charge(owner.get(), 210118, 100));
            assertFalse(ledger.charge(owner.get(), 0, 1));
        });
        configured.withPropertyValues("autovoice.invite.developer-member=" + owner.get().memberId(),
                "autovoice.invite.disable-site-model-limit=true").run(c -> {
            var store = c.getBean(InviteStore.class);
            var devices = c.getBean(DeviceAccess.class);
            var ledger = c.getBean(CostLedger.class);
            assertSame(store, devices);
            assertSame(store, ledger);
            assertTrue(ledger.charge(owner.get(), 900000, 301));
            var other = devices.activate(store.create("test").code(), "other", "other-key", "");
            assertTrue(ledger.charge(other, 900000, 100));
            assertFalse(ledger.charge(other, 1, 0));
            assertFalse(ledger.charge(other, 0, 1));
            assertFalse(ledger.charge(owner.get(), 3600000, 0));
        });
    }

    @Test void secureDefaultsAndSingleAuthority() {
        runner.run(c -> assertTrue(c.getBeansOfType(VoiceAccess.class).isEmpty()));
        var enabled = runner.withPropertyValues("autovoice.invite.enabled=true");
        enabled.run(c -> assertNotNull(c.getStartupFailure()));
        var configured = enabled.withPropertyValues(
                "autovoice.invite.public-origin=https://example.org",
                "autovoice.invite.service-token=" + UUID.randomUUID(),
                "autovoice.invite.db-path=" + dir.resolve("invite.db"),
                "autovoice.invite.member-voice-millis=60000", "autovoice.invite.member-model-units=10",
                "autovoice.invite.site-voice-millis=600000", "autovoice.invite.site-model-units=100");
        configured.run(c -> {
            assertNull(c.getStartupFailure());
            assertSame(c.getBean(VoiceAccess.class), c.getBean(UploadAccess.class));
            assertTrue(c.getBean(InviteStore.class).members().isEmpty());
            assertNotNull(c.getBean(InviteTransportFilter.class));
        });
        for (String bad : new String[]{"autovoice.invite.public-origin=http://example.org",
                "autovoice.invite.service-token=", "autovoice.invite.member-model-units=0",
                "server.forward-headers-strategy=framework"}) {
            configured.withPropertyValues(bad).run(c -> assertNotNull(c.getStartupFailure(), bad));
        }
    }
}
