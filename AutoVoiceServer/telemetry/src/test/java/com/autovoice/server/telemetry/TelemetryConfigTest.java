package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

/**
 * 装配测试（review finding 5b）：
 * <ul>
 *   <li>enabled=false → telemetryRecorder=Noop，TelemetryService/TelemetryController 均不注册</li>
 *   <li>enabled（默认 true）→ telemetryRecorder 是唯一的 TelemetryService 实例（同一 bean，
 *       避免双实例导致 Controller 与插桩 recorder 各写各的）</li>
 * </ul>
 */
class TelemetryConfigTest {

    @SpringBootApplication
    static class ConfigTestApp {
    }

    @Nested
    @SpringBootTest(classes = TelemetryConfigTest.ConfigTestApp.class,
            properties = "autovoice.telemetry.enabled=false")
    class Disabled {

        @Autowired
        ApplicationContext ctx;

        @Autowired
        TelemetryRecorder recorder;

        @Test
        void recorderIsNoopAndModuleNotAssembled() {
            assertTrue(ctx.getBeansOfType(QualityController.class).isEmpty());
            assertSame(NoopTelemetryRecorder.INSTANCE, recorder);
            assertEquals(1, ctx.getBeansOfType(TelemetryRecorder.class).size());
            assertTrue(ctx.getBeansOfType(BatchIngestPipeline.class).isEmpty());
            assertTrue(ctx.getBeansOfType(TelemetryService.class).isEmpty(),
                    "enabled=false 时 TelemetryService 不应注册");
            assertTrue(ctx.getBeansOfType(TelemetryController.class).isEmpty(),
                    "enabled=false 时 TelemetryController 不应注册");
        }
    }

    @Nested
    @SpringBootTest(classes = TelemetryConfigTest.ConfigTestApp.class,
            properties = {
                    // 保持 enabled=true（默认），仅隔离 db 落盘（随机临时库，防跨测试残留）
                    "autovoice.telemetry.db-path=${java.io.tmpdir}/autovoice-fix-${random.uuid}.db",
                    "autovoice.telemetry.audio-dir=${java.io.tmpdir}/autovoice-telemetry-test/audio"})
    class Enabled {
        @Autowired ApplicationContext context;

        @Test void qualityIsOptIn() {
            assertTrue(context.getBeansOfType(QualityController.class).isEmpty());
        }

        @Autowired
        TelemetryRecorder recorder;

        @Autowired
        TelemetryService service;

        @Test
        void recorderIsTheTelemetryServiceInstance() {
            assertEquals(1, context.getBeansOfType(TelemetryRecorder.class).size());
            assertSame(service, recorder, "recorder 应复用同一 TelemetryService bean");
        }
    }

    @Test
    void springAndManualAssemblyEachCloseOnlyOnce(@TempDir Path dir) {
        try (var pipelines = mockConstruction(BatchIngestPipeline.class)) {
            try (var service = new TelemetryService(TelemetryV2TestSupport.props(dir.resolve("manual.db"), false))) {
                assertSame(pipelines.constructed().getFirst(), service.v2Pipeline());
            }
            verify(pipelines.constructed().getFirst()).close();
            TelemetryV2LivePublisher publisher = ids -> {};
            new ApplicationContextRunner()
                    .withBean(TelemetryV2LivePublisher.class, () -> publisher)
                    .withUserConfiguration(TelemetryConfig.class, TelemetryService.class)
                    .withPropertyValues("autovoice.telemetry.enabled=true", "autovoice.telemetry.v2-enabled=true",
                            "autovoice.telemetry.db-path=" + dir.resolve("spring.db"),
                            "autovoice.telemetry.audio-dir=" + dir.resolve("audio"))
                    .run(ctx -> {
                        var service = ctx.getBean(TelemetryService.class);
                        assertSame(service, ctx.getBean(TelemetryRecorder.class));
                        assertSame(service.v2Pipeline(), ctx.getBean(BatchIngestPipeline.class));
                    });
            assertEquals(2, pipelines.constructed().size());
            verify(pipelines.constructed().getLast()).setLivePublisher(publisher);
            verify(pipelines.constructed().getLast()).close();
        }
    }

    @Test
    void controllersAndReadersDoNotOwnWritersOrBroker() {
        for (var type : java.util.List.of(TelemetryV2QueryService.class, TelemetryV2TurnQueries.class,
                TelemetryV2QueryController.class, TelemetryV2IngestController.class,
                QualityController.class, QualityQueryService.class, TelemetryController.class)) {
            for (var field : type.getDeclaredFields()) {
                assertFalse(java.util.Set.of(BatchIngestPipeline.class, TelemetryService.class,
                        SqliteTelemetryV2Store.class, SqliteTelemetryStore.class, LiveTailBroker.class).contains(field.getType()), field.toString());
            }
        }
        assertFalse(TelemetryV2LivePublisher.class.isAssignableFrom(TelemetryV2QueryService.class));
    }
}
