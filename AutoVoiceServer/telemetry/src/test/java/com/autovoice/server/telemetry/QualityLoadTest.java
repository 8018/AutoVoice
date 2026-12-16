package com.autovoice.server.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.beans.factory.annotation.Autowired;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Only a disposable loopback server. Never connect the writer to a configured deployment. */
@EnabledIfEnvironmentVariable(named="VOICE_QUALITY_LOAD",matches="1")
@SpringBootTest(classes=TelemetryConfigTest.ConfigTestApp.class,
        webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "server.address=127.0.0.1",
        "autovoice.telemetry.db-path=${java.io.tmpdir}/quality-load-${random.uuid}.db",
        "autovoice.telemetry.quality-enabled=true",
        "autovoice.telemetry.access-token=local-test-writer",
        "autovoice.telemetry.admin-token=local-test-reader"})
class QualityLoadTest {
    @Test void isolatedLoad(@LocalServerPort int port, @Autowired TelemetryProperties props) throws Exception {
        Path db = Path.of(props.dbPath());
        assertTrue(db.getFileName().toString().startsWith("quality-load-"));
        Path out = Path.of("build","quality");
        Files.createDirectories(out);
        var pb = new ProcessBuilder("python","-B","../../tools/voice_quality/load.py",
                "--base-url","http://127.0.0.1:"+port,"--db",db.toString(),"--output",out.toString());
        pb.environment().put("QUALITY_ADMIN",props.adminToken());
        pb.environment().put("QUALITY_WRITE",props.accessToken());
        var process = pb.redirectErrorStream(true).redirectOutput(out.resolve("run.log").toFile()).start();
        try {
            assertTrue(process.waitFor(6,TimeUnit.MINUTES));
            assertEquals(0,process.exitValue(),()->"See build/quality/run.log");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(db);
        }
    }
}
