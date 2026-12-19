package com.autovoice.server.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4 performance gate. Runs only with {@code VOICE_QUALITY_LOAD=1} against a disposable
 * loopback server and a fresh database. The default profile is the documented 100k-turn /
 * 7-day / 180s run; {@code VOICE_QUALITY_V2_SMOKE=1} shrinks only the corpus for local CI
 * plumbing checks and must not be reported as the full G4 result.
 */
@EnabledIfEnvironmentVariable(named = "VOICE_QUALITY_LOAD", matches = "1")
@SpringBootTest(classes = TelemetryConfigTest.ConfigTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "autovoice.telemetry.enabled=true",
        "autovoice.telemetry.v2-enabled=true",
        "autovoice.telemetry.db-path=${java.io.tmpdir}/telemetry-v2-load-${random.uuid}.db",
        "autovoice.telemetry.audio-dir=${java.io.tmpdir}/telemetry-v2-load-audio-${random.uuid}",
        "autovoice.telemetry.access-token=local-test-writer",
        "autovoice.telemetry.admin-token=local-test-reader"
})
class TelemetryV2LoadTest {

    @Test
    void isolatedLoad(@LocalServerPort int port, @Autowired TelemetryProperties props) throws Exception {
        Path db = Path.of(props.dbPath());
        assertTrue(db.getFileName().toString().startsWith("telemetry-v2-load-"));
        Path out = Path.of("build", "quality-v2");
        Files.createDirectories(out);
        List<String> command = new ArrayList<>(List.of(
                "python", "-B", "../../tools/voice_quality/load_v2.py",
                "--url", "http://127.0.0.1:" + port,
                "--seed-bulk", "--seed", "42", "--readers", "4", "--output", out.toString()));
        if ("1".equals(System.getenv("VOICE_QUALITY_V2_SMOKE"))) {
            command.addAll(List.of("--bulk-turns", "1000", "--duration", "5", "--rate", "10"));
        } else {
            command.addAll(List.of("--bulk-turns", "100000", "--duration", "180", "--rate", "10"));
        }
        var pb = new ProcessBuilder(command);
        pb.environment().put("VOICE_QUALITY_ACCESS_TOKEN", props.accessToken());
        pb.environment().put("VOICE_QUALITY_ADMIN_TOKEN", props.adminToken());
        var process = pb.redirectErrorStream(true)
                .redirectOutput(out.resolve("run.log").toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.MINUTES), "load_v2.py timed out");
            assertEquals(0, process.exitValue(), () -> "See " + out.resolve("run.log").toAbsolutePath());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            // Keep build/quality-v2/run.log and summary.json as evidence. On Windows the
            // Spring context still holds the SQLite handle while this test tears down, so
            // best-effort temp-file cleanup must never turn a load result into a failure.
            for (String suffix : new String[]{"", "-wal", "-shm"}) {
                try {
                    Files.deleteIfExists(Path.of(db + suffix));
                } catch (Exception ignored) {
                    // OS will clean the temporary directory later.
                }
            }
        }
    }
}
