package com.autovoice.server.telemetry;

import com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.contracts.invite.UploadAccess;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * telemetry 装配。recorder 策略（enabled 由 {@code autovoice.telemetry.enabled} 控制，
 * 默认 true）：
 * <ul>
 *   <li>enabled：{@link TelemetryService}（@Component + 类级 @ConditionalOnProperty）作为
 *       唯一 {@link TelemetryRecorder} 实现——此处<b>不</b>再定义 recorder bean，否则出现
 *       telemetryService/telemetryRecorder 两个同类型 bean（NoUniqueBeanDefinitionException）；</li>
 *   <li>enabled=false：TelemetryService/TelemetryController 均不注册，本类提供 Noop bean
 *       （服务端插桩零影响）。</li>
 * </ul>
 *
 * <p>{@code @EnableScheduling}：开启 {@link TelemetryService#scheduledCleanup()} 的每日
 * 清理（review finding 1）——全仓唯一 @EnableScheduling，无重复；TelemetryService 禁用
 * 时不注册 bean，调度自然不生效。</p>
 */
@Configuration
@EnableConfigurationProperties(TelemetryProperties.class)
@EnableScheduling
public class TelemetryConfig implements WebMvcConfigurer {

    private final TelemetryProperties properties;

    @Value("${autovoice.telemetry.quality-restricted:false}")
    private boolean restricted;

    @Value("${autovoice.invite.enabled:false}")
    private boolean invite;

    @Autowired
    private ObjectProvider<UploadAccess> uploads;

    public TelemetryConfig(TelemetryProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (restricted) registry.addInterceptor(new QualityClientGuard())
                .addPathPatterns("/telemetry", "/telemetry/**", "/api/telemetry/**", "/api/v2/telemetry/**");
        registry.addInterceptor(
                new TelemetryAuthInterceptor(properties.accessToken(), properties.adminToken(),
                        properties.viewerToken(), invite, uploads))
                .addPathPatterns("/api/telemetry/**", "/api/v2/telemetry/**");
    }

    @Bean
    @ConditionalOnExpression("${autovoice.telemetry.enabled:true} and ${autovoice.telemetry.quality-enabled:false}")
    QualityQueryService qualityQueries(TelemetryService service) {
        return service.qualityQueries();
    }

    /**
     * The single v2 writer pipeline is owned by TelemetryService (so manually constructed
     * services and Spring share the same lifecycle). Disable inferred close on the alias bean.
     */
    @Bean(destroyMethod = "")
    @ConditionalOnExpression("${autovoice.telemetry.enabled:true} and ${autovoice.telemetry.v2-enabled:false}")
    public BatchIngestPipeline batchIngestPipeline(ObjectProvider<TelemetryService> services,
                                                   ObjectProvider<TelemetryV2LivePublisher> publishers) {
        TelemetryService service = services.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("v2-enabled requires autovoice.telemetry.enabled=true");
        }
        BatchIngestPipeline pipeline = service.v2Pipeline();
        pipeline.setLivePublisher(publishers.getIfAvailable());
        return pipeline;
    }

    @Bean
    @ConditionalOnProperty(prefix = "autovoice.telemetry", name = "enabled",
            havingValue = "false")
    public TelemetryRecorder noopTelemetryRecorder() {
        return NoopTelemetryRecorder.INSTANCE;
    }
}
