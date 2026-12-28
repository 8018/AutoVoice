package com.autovoice.server.app;

import com.autovoice.server.navigationmodel.NavigationModelPolicy;
import com.autovoice.server.contracts.StageGate;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.asrgateway.AliyunAsrProvider;
import com.autovoice.server.asrgateway.AliyunTokenClient;
import com.autovoice.server.asrgateway.IflytekIatAsrProvider;
import com.autovoice.server.contracts.asr.AsrProvider;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.businesscatalog.NavigationRoutePreview;
import com.autovoice.server.contracts.tools.ToolExecutor.ToolProvider;
import com.autovoice.server.businesscatalog.TravelGuideProvider;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.skillmcp.SystemPromptStore;
import okhttp3.OkHttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;

import java.time.Clock;
import java.util.List;

/** Shared ASR, business LLM and navigation assembly for both speech build variants. */
@Configuration
public class BusinessBackendConfig {
    @org.springframework.beans.factory.annotation.Value("${autovoice.invite.enabled:false}")
    private boolean invited;
    private BusinessToolAssembly.ReadSettings reads = BusinessToolAssembly.ReadSettings.OFF;

    @org.springframework.beans.factory.annotation.Autowired
    void readSettings(org.springframework.core.env.Environment environment) {
        reads = BusinessToolAssembly.ReadSettings.from(environment);
    }

    @Bean
    public AgentExecutionRuntime agentExecutionRuntime() {
        return new AgentExecutionRuntime();
    }

    @Bean
    public Clock businessClock() {
        return Clock.systemUTC();
    }

    @Bean
    public AliyunTokenClient aliyunTokenClient(
                                                AppConfig.AutovoiceProperties props) {
        return AliyunTokenClient.create(
                props.secrets().aliyunAk(), props.secrets().aliyunSk());
    }

    @Bean
    public AsrProvider businessAsrProvider(AliyunTokenClient tokenClient,
                                           Clock clock, AppConfig.AutovoiceProperties props) {
        return switch (props.providers().asr()) {
            case "iflytek" -> new IflytekIatAsrProvider(props.secrets().xfyunAppid(),
                    props.secrets().xfyunApiKey(), props.secrets().xfyunApiSecret(),
                    IflytekIatAsrProvider.DEFAULT_ENDPOINT, clock);
            case "aliyun" -> new AliyunAsrProvider(props.secrets().aliyunNlsAppkey(),
                    AliyunAsrProvider.DEFAULT_ENDPOINT, tokenClient::token);
            default -> throw new IllegalArgumentException(
                    "unknown providers.asr: " + props.providers().asr() + " (iflytek | aliyun)");
        };
    }

    @Bean(destroyMethod = "close")
    public LlmProvider businessLlmProvider(OkHttpClient client,
                                           AppConfig.AutovoiceProperties props,
                                           TelemetryRecorder recorder,
                                           McpSkillRegistry registry,
                                           SystemPromptStore promptStore,
                                           AgentExecutionRuntime agentRuntime) {
        if (!"deepseek".equals(props.providers().llm())) {
            throw new IllegalArgumentException(
                    "unknown providers.llm: " + props.providers().llm() + " (deepseek)");
        }
        ToolProvider businessTools = BusinessToolAssembly.businessTools(registry, reads.policy(businessClock(), false));
        return new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, new GatewayModelTransport(client), props.secrets().deepseekApiKey(),
                DeepSeekLlmProvider.DEFAULT_ENDPOINT,
                invited ? com.autovoice.server.contracts.invite.InviteRecorder.requireIdentity(recorder) : recorder,
                businessTools,
                DeepSeekLlmProvider.DEFAULT_TOOL_LOOP_BUDGET_MS,
                null, null, agentRuntime);
    }

    @Bean(destroyMethod = "close")
    public com.autovoice.server.businesscatalog.context.LocationContextEnricher locationContextEnricher(
            McpSkillRegistry registry) {
        return new LocationContextService((context, deadline, gate) -> registry.currentSnapshot()
                .capability(NavigationCapability.Bound.class)
                .map(bound -> bound.enrichLocation(context, deadline, gate)).orElse(context));
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(com.autovoice.server.navigationmodel.NavigationAttributeSource.class)
    public com.autovoice.server.navigationmodel.NavigationAttributeSource navigationAttributeSource() {
        return com.autovoice.server.navigationmodel.NavigationAttributeSource.UNAVAILABLE;
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(com.autovoice.server.navigationmodel.NavigationChargingSource.class)
    public com.autovoice.server.navigationmodel.NavigationChargingSource navigationChargingSource() {
        return com.autovoice.server.navigationmodel.NavigationChargingSource.UNAVAILABLE;
    }

    @Bean
    public com.autovoice.server.contracts.dialogue.BusinessDialogue businessDialogue(
            @Value("${autovoice.business-dialogue.enabled:false}") boolean enabled,
            List<com.autovoice.server.businessdialogue.BusinessDomainPolicy> policies) {
        return enabled && !policies.isEmpty()
                ? new com.autovoice.server.businessdialogue.BusinessDialogueService(policies)
                : com.autovoice.server.contracts.dialogue.BusinessDialogue.NONE;
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(NavigationTurnService.Verifier.class)
    public NavigationTurnService.Verifier navigationVerifier() {
        // Static POIs have no live attributes. Their evidence is the matched, unexpired source snapshot.
        // Live charging and opening conditions use the observation service and never enter this branch.
        return (connection,digest,version,resolution,stops,evidence) -> {
            for (int i = 0; i < stops.size(); i++) {
                var id = stops.get(i);
                var ref = evidence.get(i);
                var stop = resolution.stops().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
                var candidate = stop.result().places().stream().filter(p -> p.evidenceRef().equals(ref)).findFirst();
                if (candidate.isEmpty()) return NavigationTurnService.Review.CHANGED;
                if (!stop.query().filterKey().isEmpty() && candidate.get().evidence().isEmpty())
                    return NavigationTurnService.Review.UNAVAILABLE;
            }
            return NavigationTurnService.Review.VALID;
        };
    }

    @Bean
    public NavigationTurnService navigationTurns(org.springframework.core.env.Environment environment,
            McpSkillRegistry registry, AgentExecutionRuntime runtime, Clock clock,
            com.autovoice.server.navigationmodel.NavigationAttributeSource attributes,
            com.autovoice.server.navigationmodel.NavigationChargingSource charging, NavigationTurnService.Verifier verifier) {
        return new NavigationTurnService(
                () -> environment.getProperty("autovoice.navigation.proposal-enabled",Boolean.class,false),
                registry,runtime,clock,
                text -> attributes.supports(text) || charging.supports(text),verifier,
                new NavigationEvidenceService(attributes, charging, clock));
    }

    @Bean
    public NavigationRoutePreview navigationRoutePreview(McpSkillRegistry registry, AgentExecutionRuntime runtime) {
        return new NavigationRoutePreview() {
            @Override public boolean available() {
                return registry.currentSnapshot().capability(NavigationCapability.Bound.class)
                        .map(NavigationCapability.Bound::available).orElse(false);
            }

            @Override public java.util.concurrent.CompletableFuture<Result> plan(Request request) {
                return plan(request, StageGate.OPEN);
            }

            @Override public java.util.concurrent.CompletableFuture<Result> plan(Request request, StageGate gate) {
                return NavigationTurnService.submitRead(runtime, gate,
                        () -> registry.currentSnapshot().capability(NavigationCapability.Bound.class)
                        .map(bound -> bound.preview(request, gate))
                        .orElseGet(() -> Result.failure(request.operationId(), Status.UNAVAILABLE)));
            }
        };
    }

    @Bean(destroyMethod = "close")
    public TravelGuideProvider travelGuideProvider(OkHttpClient client,
            AppConfig.AutovoiceProperties props,
            @Value("${TENCENT_SEARCHPRO_API_KEY:}") String searchKey,
            @Value("${TENCENTCLOUD_SECRET_ID:}") String secretId,
            @Value("${TENCENTCLOUD_SECRET_KEY:}") String secretKey) {
        boolean standard = !secretId.isBlank() && !secretKey.isBlank();
        return new TravelGuideService(client, searchKey, secretId, secretKey,
                props.secrets().deepseekApiKey(),
                standard ? "https://wsa.tencentcloudapi.com/"
                        : "https://api.wsa.cloud.tencent.com/SearchPro",
                DeepSeekLlmProvider.DEFAULT_ENDPOINT);
    }
}
