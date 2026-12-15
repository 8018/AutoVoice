package com.autovoice.server.app;

import com.autovoice.server.navigation.NavigationModelPolicy;
import com.autovoice.server.agentloop.AgentExecutionRuntime;
import com.autovoice.server.navigation.NavigationCandidateReplies;
import com.autovoice.server.asrgateway.AliyunAsrProvider;
import com.autovoice.server.asrgateway.AliyunTokenClient;
import com.autovoice.server.asrgateway.IflytekIatAsrProvider;
import com.autovoice.server.contracts.AsrProvider;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.NavigationDialog;
import com.autovoice.server.contracts.NavigationRoutePreview;
import com.autovoice.server.contracts.ToolProvider;
import com.autovoice.server.contracts.TravelGuideProvider;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import com.autovoice.server.navigation.NavigationDialogService;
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
    private final TelemetryRecorder navigationRecorder;

    public BusinessBackendConfig() {
        this(com.autovoice.server.contracts.telemetry.NoopTelemetryRecorder.INSTANCE);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BusinessBackendConfig(TelemetryRecorder navigationRecorder) {
        this.navigationRecorder = navigationRecorder;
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
    public AliyunTokenClient aliyunTokenClient(OkHttpClient client,
                                                AppConfig.AutovoiceProperties props) {
        return new AliyunTokenClient(
                client, props.secrets().aliyunAk(), props.secrets().aliyunSk());
    }

    @Bean
    public AsrProvider businessAsrProvider(OkHttpClient client, AliyunTokenClient tokenClient,
                                           Clock clock, AppConfig.AutovoiceProperties props) {
        return switch (props.providers().asr()) {
            case "iflytek" -> new IflytekIatAsrProvider(client, props.secrets().xfyunAppid(),
                    props.secrets().xfyunApiKey(), props.secrets().xfyunApiSecret(),
                    IflytekIatAsrProvider.DEFAULT_ENDPOINT, clock);
            case "aliyun" -> new AliyunAsrProvider(client, props.secrets().aliyunNlsAppkey(),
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
        ToolProvider businessTools = BusinessToolAssembly.businessTools(registry);
        return new DeepSeekLlmProvider(NavigationModelPolicy.INSTANCE, client, props.secrets().deepseekApiKey(),
                DeepSeekLlmProvider.DEFAULT_ENDPOINT, recorder, businessTools,
                DeepSeekLlmProvider.DEFAULT_TOOL_LOOP_BUDGET_MS,
                null, null, agentRuntime);
    }

    @Bean(destroyMethod = "close")
    public com.autovoice.server.contracts.LocationContextEnricher locationContextEnricher(
            McpSkillRegistry registry) {
        return new LocationContextService((context, deadline) -> registry.currentSnapshot()
                .capability(NavigationCapability.Bound.class)
                .map(bound -> bound.enrichLocation(context, deadline)).orElse(context));
    }

    public com.autovoice.server.contracts.BusinessDialogue businessDialogue(
            boolean enabled,
            McpSkillRegistry registry, AgentExecutionRuntime runtime) {
        return businessDialogue(enabled,registry,runtime,com.autovoice.server.navigation.NavigationAttributeSource.UNAVAILABLE);
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(com.autovoice.server.navigation.NavigationAttributeSource.class)
    public com.autovoice.server.navigation.NavigationAttributeSource navigationAttributeSource() {
        return com.autovoice.server.navigation.NavigationAttributeSource.UNAVAILABLE;
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(com.autovoice.server.navigation.NavigationChargingSource.class)
    public com.autovoice.server.navigation.NavigationChargingSource navigationChargingSource() {
        return com.autovoice.server.navigation.NavigationChargingSource.UNAVAILABLE;
    }

    @Bean
    public com.autovoice.server.contracts.BusinessDialogue businessDialogue(@Value("${autovoice.business-dialogue.enabled:false}") boolean enabled,McpSkillRegistry registry,
            AgentExecutionRuntime runtime,com.autovoice.server.navigation.NavigationAttributeSource attributes,
            com.autovoice.server.navigation.NavigationChargingSource charging) {
        if (!enabled) return com.autovoice.server.contracts.BusinessDialogue.NONE;
        return new com.autovoice.server.businessdialogue.BusinessDialogueService(List.of(
                new com.autovoice.server.navigation.NavigationBusinessPolicy((context, arguments) -> {
                    var trace = com.autovoice.server.navigationcap.NavigationTrace.create(navigationRecorder,
                            (String) context.attrs().get("requestId"), "");
                    return runtime.submitToolRead(() -> NavigationCandidateReplies.fromResolution(
                            registry.callToolWithTrace(NavigationCandidateReplies.RESOLVE_TOOL, arguments, trace)).orElseThrow());
                },attributes,charging,Clock.systemUTC())));
    }

    public com.autovoice.server.contracts.BusinessDialogue businessDialogue(
            boolean enabled,McpSkillRegistry registry,
            AgentExecutionRuntime runtime,com.autovoice.server.navigation.NavigationAttributeSource source) {
        return businessDialogue(enabled,registry,runtime,source,com.autovoice.server.navigation.NavigationChargingSource.UNAVAILABLE);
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
            com.autovoice.server.navigation.NavigationAttributeSource attributes,
            com.autovoice.server.navigation.NavigationChargingSource charging, NavigationTurnService.Verifier verifier) {
        return new NavigationTurnService(
                () -> environment.getProperty("autovoice.navigation.proposal-enabled",Boolean.class,false),
                registry,runtime,clock,
                text -> attributes.supports(text) || charging.supports(text),verifier,
                new NavigationEvidenceService(attributes, charging, clock));
    }

    @Bean
    public NavigationDialog navigationDialog(McpSkillRegistry registry, AgentExecutionRuntime agentRuntime) {
        return new NavigationDialogService(arguments -> agentRuntime.submitToolRead(() ->
                NavigationCandidateReplies.fromResolution(registry.callTool(
                        NavigationCandidateReplies.RESOLVE_TOOL, arguments)).orElseThrow()));
    }

    @Bean
    public NavigationRoutePreview navigationRoutePreview(McpSkillRegistry registry, AgentExecutionRuntime runtime) {
        return new NavigationRoutePreview() {
            @Override public boolean available() {
                return registry.currentSnapshot().capability(NavigationCapability.Bound.class)
                        .map(NavigationCapability.Bound::available).orElse(false);
            }

            @Override public java.util.concurrent.CompletableFuture<Result> plan(Request request) {
                return runtime.submitToolRead(() -> registry.currentSnapshot().capability(NavigationCapability.Bound.class)
                        .map(bound -> bound.preview(request))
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
