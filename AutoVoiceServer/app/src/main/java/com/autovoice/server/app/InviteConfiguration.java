package com.autovoice.server.app;

import com.autovoice.server.app.AppConfig.AutovoiceProperties.Gateway;
import com.autovoice.server.app.invite.core.SqliteInviteStore;
import com.autovoice.server.app.invite.proof.InviteProofService;
import com.autovoice.server.contracts.cost.CostLedger;
import com.autovoice.server.contracts.invite.DeviceAccess;
import com.autovoice.server.telemetry.TelemetryProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import java.nio.file.Path;
import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "autovoice.invite.enabled", havingValue = "true")
class InviteConfiguration {
    private static final String PREFIX = "autovoice.invite.";

    @Bean
    SqliteInviteStore inviteStore(Environment env, Gateway gateway, TelemetryProperties telemetry) {
        if (!gateway.authEnabled()) throw new IllegalStateException("Invite mode requires gateway authentication");
        String secret = env.getRequiredProperty(PREFIX + "service-token");
        if (secret.isBlank() || secret.length() < 32 || !secret.equals(secret.strip())
                || secret.equals(telemetry.adminToken()) || secret.equals(telemetry.viewerToken())
                || secret.equals(telemetry.accessToken())) {
            throw new IllegalStateException("Set an independent invitation service token of at least 32 characters");
        }
        if (telemetry.enabled() && (telemetry.adminToken().isBlank()
                || telemetry.adminToken().equals(telemetry.viewerToken()))) {
            throw new IllegalStateException("Separate telemetry administrator credentials required");
        }
        if (!"none".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy", "none"))) {
            throw new IllegalStateException("Invite mode requires server.forward-headers-strategy=none");
        }
        String db = env.getRequiredProperty(PREFIX + "db-path");
        if (db.isBlank() || Path.of(db).toAbsolutePath().normalize().equals(
                Path.of(telemetry.dbPath()).toAbsolutePath().normalize())) {
            throw new IllegalStateException("Set a separate invitation database path");
        }
        return new SqliteInviteStore(Path.of(db), Clock.systemUTC(),
                env.getRequiredProperty(PREFIX + "member-voice-millis", Long.class),
                env.getRequiredProperty(PREFIX + "member-model-units", Long.class),
                env.getRequiredProperty(PREFIX + "site-voice-millis", Long.class),
                env.getRequiredProperty(PREFIX + "site-model-units", Long.class),
                env.getProperty(PREFIX + "developer-member", java.util.UUID.class),
                env.getProperty(PREFIX + "disable-site-model-limit", Boolean.class, false));
    }

    @Bean
    InviteProofService inviteProofService(DeviceAccess devices, CostLedger costs, Environment env) {
        return new InviteProofService(devices, costs, Clock.systemUTC(), env.getRequiredProperty(PREFIX + "public-origin"));
    }

    @Bean
    InviteTransportFilter inviteTransportFilter(Environment env) {
        return new InviteTransportFilter(env.getProperty(PREFIX + "trust-loopback-proxy", Boolean.class, false));
    }
}
