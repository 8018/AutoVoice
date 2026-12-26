package com.autovoice.server.app;

import org.springframework.beans.factory.annotation.Value;
import com.autovoice.server.safety.SafetySync;
import com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider;
import com.autovoice.server.contracts.TtsProvider;
import com.autovoice.server.contracts.telemetry.TelemetryRecorder;
import com.autovoice.server.gateway.VoiceGatewayHandler;
import com.autovoice.server.nlu.NluService;
import com.autovoice.server.session.SessionRegistry;
import com.autovoice.server.skillmcp.McpSkillRegistry;
import com.autovoice.server.navigationcap.DeepSeekPlaceSearch;
import com.autovoice.server.navigationcap.NavigationCapability;
import com.autovoice.server.navigationcap.NavigationSearchPolicy;
import com.autovoice.server.skillmcp.ChatSystemPromptStore;
import com.autovoice.server.skillmcp.McpToolSession;
import com.autovoice.server.skillmcp.SkillPlatformClient;
import com.autovoice.server.skillmcp.SystemPromptStore;
import com.autovoice.server.skillmcp.ToolInjector;
import com.autovoice.server.ttsgateway.RemoteTtsProvider;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * 云端公共装配：构建参数 {@code -PvoiceBackend=classic|omni} 选择在线语音后端，
 * 本类装配两种后端共用的 nlu、TTS、Skill/MCP、Gateway 与遥测组件并注入
 * {@link VoiceGatewayHandler}（每连接 pipeline + RaceArbiter 由 handler 内部构建）。
 *
 * <p>Classic 变体读取 {@code autovoice.providers.llm/asr}；Omni 变体是混合后端：默认
 * ASR → DeepSeek 处理业务，显式进入闲聊域后使用 qwen3.5-omni-plus-realtime。TTS 保持独立服务，
 * Skill/MCP 平台共用基础设施，但 prompt 与工具按 llm/chat 域隔离。
 * secrets 全部来自环境变量占位符，无 env 也能启动（provider 调用时才失败）。</p>
 */
@Configuration
@EnableConfigurationProperties(AppConfig.AutovoiceProperties.class)
public class AppConfig {
    @Bean
    public AutovoiceProperties.Gateway gatewayProperties(AutovoiceProperties props) {
        return props.gateway();
    }

    @Bean(destroyMethod = "close")
    public SafetySync safetySync(@Value("${autovoice.content-safety.url:}") String url,
                                 @Value("${autovoice.content-safety.service-token:}") String token,
                                 @Value("${autovoice.content-safety.poll-ms:15000}") long pollMs) {
        return new SafetySync(url, token, pollMs);
    }


    private final NavigationSearchPolicy navigationPolicy;
    private org.springframework.beans.factory.ObjectProvider<com.autovoice.server.contracts.invite.VoiceAccess> inviteAccess;

    // Resolve lazily: the enrollment service depends on the gateway configuration bean above.
    @org.springframework.beans.factory.annotation.Autowired
    void configureInvitation(@Value("${autovoice.invite.enabled:false}") boolean enabled,
            org.springframework.beans.factory.ObjectProvider<com.autovoice.server.contracts.invite.VoiceAccess> access) {
        if (enabled) inviteAccess = access;
    }

    AppConfig() { this.navigationPolicy = NavigationSearchPolicy.DEFAULT; }

    @org.springframework.beans.factory.annotation.Autowired
    public AppConfig(org.springframework.core.env.Environment env) {
        var defaults = NavigationSearchPolicy.DEFAULT;
        String prefix = "autovoice.navigation.policy.";
        navigationPolicy = new NavigationSearchPolicy(
                env.getProperty(prefix + "recall-limit", Integer.class, defaults.recallLimit()),
                env.getProperty(prefix + "detail-limit", Integer.class, defaults.detailLimit()),
                env.getProperty(prefix + "rail-limit", Integer.class, defaults.railLimit()),
                env.getProperty(prefix + "reference-radius-meters", Integer.class, defaults.referenceRadiusMeters()),
                env.getProperty(prefix + "vehicle-radius-meters", Integer.class, defaults.vehicleRadiusMeters()),
                env.getProperty(prefix + "minimum-interval-ms", Integer.class, defaults.minimumIntervalMs()),
                env.getProperty(prefix + "backoff-ms", Integer.class, defaults.backoffMs()));
    }

    /** {@code autovoice.*} 配置（constructor binding）。 */
    @ConfigurationProperties(prefix = "autovoice")
    public record AutovoiceProperties(Arbitration arbitration, Providers providers, Secrets secrets,
                                      Nlu nlu, Tts tts, Gateway gateway,
                                      SkillManager skillManager) {

        /** 配置缺省时（yml 未配 autovoice.gateway.*）：鉴权关、设备表空、连接上限 32；
         *  skill-manager 缺省：平台空白（MCP 工具不注入）、轮询 600s。 */
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public AutovoiceProperties {
            gateway = gateway == null ? new Gateway(false, "{}", 32, 1_920_000) : gateway;
            skillManager = skillManager == null ? new SkillManager("", "", 600_000) : skillManager;
        }

        public record Arbitration(long safetyTimeoutMs, long nluGraceMs) {
        }

        public record Providers(String llm, String asr, String tts) {
        }

        /** secrets 全部 ${VAR:} 空默认：不写入任何 secret 字面值。 */
        public record Secrets(String xfyunAppid, String xfyunApiKey, String xfyunApiSecret,
                              String deepseekApiKey, String aliyunAk, String aliyunSk,
                              String aliyunNlsAppkey, String dashscopeApiKey,
                              String dashscopeWorkspaceId) {
        }

        public record Nlu(String endpoint, long timeoutMs) {}

        /**
         * TTS 播报链路（M4 独立服务）：remoteUrl 指向 tts-server 的 /tts 端点，网关纯转发
         * （RemoteTtsProvider）；合成与缓存（CachedTtsProvider）归 TTS 服务侧，多实例 =
         * TTS_PORT 换端口部署。默认本机 8082（本地需同时起 tts-server；服务挂掉 → TTS_FAILED
         * → 端侧文本兜底，不崩识别链路）。
         */
        public record Tts(String remoteUrl) {

            public Tts {
                remoteUrl = remoteUrl == null || remoteUrl.isBlank()
                        ? "http://127.0.0.1:8082/tts" : remoteUrl;
            }
        }

        /**
         * 接入网关策略（多设备加固 M1）：auth-enabled 默认 false（本地裸连兼容）；devices 为
         * {@code {deviceId: token}} 表（env 注入 JSON 字符串，如
         * {@code AUTOVOICE_GATEWAY_AUTH_DEVICES={"demo-1":"..."}}，值不打印）。部署实测 Boot
         * 无 String→Map 转换器（ConverterNotFoundException），故组件按字符串接收、由
         * {@link #authDevicesMap()} 解析；max-connections 默认 32，超限新连接 close(4001)。
         */
        public record Gateway(boolean authEnabled, String authDevices, int maxConnections, int maxAudioBytes,
                              int maxConnectionsPerDevice, long helloDeadlineMs,
                              long drainTimeoutMs, boolean turnTerminalEnabled) {

            public Gateway(boolean authEnabled, String authDevices, int maxConnections, int maxAudioBytes,
                           int maxConnectionsPerDevice, long helloDeadlineMs, long drainTimeoutMs) {
                this(authEnabled, authDevices, maxConnections, maxAudioBytes, maxConnectionsPerDevice,
                        helloDeadlineMs, drainTimeoutMs, false);
            }

            /** 兼容构造(历史配置/测试):每设备 4 连接、hello 截止 10s、排空期限 30s。 */
            public Gateway(boolean authEnabled, String authDevices, int maxConnections, int maxAudioBytes) {
                this(authEnabled, authDevices, maxConnections, maxAudioBytes, 4, 10_000, 30_000);
            }

            private static final ObjectMapper JSON = new ObjectMapper();

            @ConstructorBinding
            public Gateway {
                authDevices = authDevices == null || authDevices.isBlank() ? "{}" : authDevices;
                maxConnections = maxConnections < 1 ? 32 : maxConnections;
                maxAudioBytes = maxAudioBytes < 1 ? 1_920_000 : maxAudioBytes;
                maxConnectionsPerDevice = maxConnectionsPerDevice < 1 ? 4 : maxConnectionsPerDevice;
                helloDeadlineMs = helloDeadlineMs < 1 ? 10_000 : helloDeadlineMs;
                drainTimeoutMs = drainTimeoutMs < 1 ? 30_000 : drainTimeoutMs;
            }

            public Gateway(boolean authEnabled, String authDevices, int maxConnections) {
                this(authEnabled, authDevices, maxConnections, 1_920_000);
            }

            /** 解析 {@code {deviceId: token}} 设备表；非法 JSON 快速失败（鉴权配置错误不应静默）。 */
            public Map<String, String> authDevicesMap() {
                try {
                    return JSON.readValue(authDevices, new TypeReference<Map<String, String>>() {});
                } catch (Exception e) {
                    throw new IllegalArgumentException(
                            "AUTOVOICE_GATEWAY_AUTH_DEVICES 不是合法的 {deviceId: token} JSON map (length="
                                    + authDevices.length() + ")", e);
                }
            }
        }

        /**
         * skill 平台接入（MCP 工具注入）：url 空白 → 平台未接入（SkillPlatformClient.isEnabled=false，
         * registry 快照恒空、不注入任何 MCP 工具）；serviceToken 同时用于拉取请求与 webhook
         * 端点鉴权（X-Skill-Service-Token）；pollMs 为 registry 定时兜底轮询周期（<1 视为 600s）。
         */
        public record SkillManager(String url, String serviceToken, long pollMs) {

            public SkillManager {
                url = url == null || url.isBlank() ? "" : url;
                serviceToken = serviceToken == null ? "" : serviceToken;
                pollMs = pollMs < 1 ? 600_000 : pollMs;
            }
        }
    }

    @Bean
    public OkHttpClient okHttpClient() {
        return new OkHttpClient();
    }

    /**
     * Tomcat JSR-356 容器缓冲：Tomcat 默认消息缓冲仅 8192 字节，整帧（Whole handler）
     * 超过即关连接（1009 buffer too small）。调大到 256KB：16KB 单帧 PCM 与
     * protocol.md §4.4 约定的一次下发的超大 base64 reply（64KB 音频 ≈ 87KB base64）都放得下。
     */
    @Bean
    public ServletServerContainerFactoryBean webSocketContainerFactoryBean() {
        ServletServerContainerFactoryBean factory = new ServletServerContainerFactoryBean();
        factory.setMaxTextMessageBufferSize(256 * 1024);
        factory.setMaxBinaryMessageBufferSize(256 * 1024);
        factory.setMaxSessionIdleTimeout(30 * 60 * 1000L);
        return factory;
    }

    @Bean
    public SessionRegistry sessionRegistry() {
        return new SessionRegistry();
    }

    /** skill 平台拉取客户端：url 空白 → 功能关闭（fetchEnabled 空表，MCP 工具不注入）。 */
    @Bean
    public SkillPlatformClient skillPlatformClient(OkHttpClient client, AutovoiceProperties props) {
        AutovoiceProperties.SkillManager sm = props.skillManager();
        return new SkillPlatformClient(client, sm.url(), sm.serviceToken());
    }

    /** 平台 system prompt 运行时快照：registry 刷新写入，LLM 读取（未配置回退 provider 默认）。 */
    @Bean
    public SystemPromptStore systemPromptStore() {
        return new SystemPromptStore();
    }

    /** Qwen S2S 闲聊域独立提示词快照。 */
    @Bean
    public ChatSystemPromptStore chatSystemPromptStore() {
        return new ChatSystemPromptStore();
    }

    /** 启用的 skill 会话快照：异步首拉 + 定时兜底轮询 + webhook 触发重拉（SkillRefreshController）。 */
    @Bean
    public McpSkillRegistry mcpSkillRegistry(SkillPlatformClient platformClient,
                                             SystemPromptStore promptStore,
                                             ChatSystemPromptStore chatPromptStore,
                                             AutovoiceProperties props, OkHttpClient client,
                                             @org.springframework.beans.factory.annotation.Value("${autovoice.navigation.search-provider:${AUTOVOICE_NAVIGATION_SEARCH_PROVIDER:amap}}") String searchProvider) {
        NavigationCapability.PlaceSearch placeSearch = switch (searchProvider) {
            case "amap" -> null;
            case "deepseek" -> {
                if (props.secrets() == null || props.secrets().deepseekApiKey() == null
                        || props.secrets().deepseekApiKey().isBlank()) {
                    throw new IllegalStateException("DeepSeek search requires a configured API key");
                }
                yield new DeepSeekPlaceSearch(client, props.secrets().deepseekApiKey());
            }
            default -> throw new IllegalStateException("autovoice.navigation.search-provider must be amap or deepseek");
        };
        ToolInjector dynamic = BusinessToolAssembly.dynamicInjector();
        McpSkillRegistry registry = new McpSkillRegistry(platformClient, dynamic, promptStore, chatPromptStore,
                props.skillManager().pollMs(), 5_000,
                (cfg, timeout) -> {
                    try {
                        return McpToolSession.connect(cfg, timeout);
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                }, BusinessToolAssembly.capabilities(placeSearch, navigationPolicy),
                com.autovoice.server.safety.ContentSafety::requireAllowed);
        registry.start();
        return registry;
    }

    /**
     * 平台 webhook 接收端点（/api/internal/skills/refresh）：service-token 校验后触发重拉。
     * 显式 @Bean 定义覆盖组件扫描装配（SkillRefreshController 同时是 @RestController）：
     * serviceToken 由此方法注入，删掉本 @Bean 会让扫描装配因 String 构造参数失败。
     */
    @Bean
    public SkillRefreshController skillRefreshController(McpSkillRegistry registry, AutovoiceProperties props) {
        AutovoiceProperties.SkillManager sm = props.skillManager();
        // 平台已接入（url 非空）但 token 空白 = webhook 端点静默开门：启动期快速失败
        if (!sm.url().isBlank() && sm.serviceToken().isBlank()) {
            throw new IllegalStateException(
                    "autovoice.skill-manager.service-token 不能为空（SKILL_SERVICE_TOKEN）：已配置 skill-manager.url");
        }
        return new SkillRefreshController(registry, sm.serviceToken());
    }

    @Bean
    public SkillRuntimeController skillRuntimeController(McpSkillRegistry registry, AutovoiceProperties props,
            @org.springframework.beans.factory.annotation.Value("${AUTOVOICE_INSTANCE_ID:default}") String instanceId,
            @org.springframework.beans.factory.annotation.Value("${autovoice.navigation.search-provider:${AUTOVOICE_NAVIGATION_SEARCH_PROVIDER:amap}}") String provider) {
        return new SkillRuntimeController(registry,props.skillManager().serviceToken(),instanceId,
                SkillRuntimeController.installedBuild(),provider,navigationPolicy);
    }

    /** TTS 转发（M4 独立服务）：网关不本地合成，HTTP 转发 tts-server /tts（RemoteTtsProvider）。 */
    @Bean
    public TtsProvider ttsProvider(OkHttpClient client, AutovoiceProperties props) {
        if (!"aliyun".equals(props.providers().tts())) {
            throw new IllegalArgumentException(
                    "unknown providers.tts: " + props.providers().tts() + " (aliyun)");
        }
        return new RemoteTtsProvider(client, props.tts().remoteUrl());
    }

    @Bean
    public NluService nluService(AutovoiceProperties props) {
        var cfg = props.nlu();
        if (cfg == null || cfg.endpoint() == null || cfg.endpoint().isBlank()) return NluService.NONE;
        return NluService.rex(java.net.URI.create(cfg.endpoint()), cfg.timeoutMs());
    }

    /**
     * 网关 WS 处理器：仲裁参数（safety / nlu 宽限期）与接入策略
     * （鉴权/连接上限，M1）均来自配置；每连接的 RaceArbiter 复用 handler 内部 daemon 调度线程池（随 JVM 退出）。
     */
    /** D12a:服务就绪与排空状态(健康探针只读内存状态,不触网)。 */
    @Bean
    public com.autovoice.server.app.health.ServiceReadiness serviceReadiness(
            AutovoiceProperties props) {
        return new com.autovoice.server.app.health.ServiceReadiness(
                System::currentTimeMillis, props.gateway().drainTimeoutMs());
    }

    /**
     * D12a/D16:就绪接线——应用启动完成时声明必需组件并置为 READY。
     *
     * <p>必需组件(缺失/未就绪即不接流量):`config`(配置装配成功;生产 profile 已由
     * {@link ProductionConfigGuard} fail-closed 校验)、`gateway`(WS 处理器装配完成)。
     * 可降级组件(`skill-registry`/`tts`)只登记不阻断——单个可选依赖
     * 失败不摘除整体业务。</p>
     *
     * <p>该 runner 在装配全部成功后才执行;故应用起不来的情况根本不会标记就绪
     * (不会误报"坏配置部署成功")。</p>
     */
    @Bean
    public org.springframework.boot.ApplicationRunner readinessInitializer(
            com.autovoice.server.app.health.ServiceReadiness readiness) {
        return args -> {
            readiness.registerCritical("config");
            readiness.registerCritical("gateway");
            readiness.registerDegradable("skill-registry");
            readiness.registerDegradable("tts");
            readiness.markReady("config");
            readiness.markReady("gateway");
            // 可降级组件:装配完成即 READY(供排障观察);运行时若探测到故障再 markFailed,
            // 但不阻断整体就绪——PENDING 会让人误读为"未接线"
            readiness.markReady("skill-registry");
            readiness.markReady("tts");
        };
    }

    @Bean
    public com.autovoice.server.app.health.HealthController healthController(
            com.autovoice.server.app.health.ServiceReadiness readiness, VoiceGatewayHandler gateway) {
        return new com.autovoice.server.app.health.HealthController(readiness, gateway);
    }

    public VoiceGatewayHandler voiceGatewayHandler(OnlineSpeechProvider online,
                                                   TtsProvider tts, NluService nlu,
                                                   SessionRegistry registry,
                                                   AutovoiceProperties props,
                                                   TelemetryRecorder recorder,
                                                   com.autovoice.server.businesscatalog.NavigationRoutePreview routePreview) {
        return voiceGatewayHandler(online,tts,nlu,registry,props,recorder,routePreview,
                com.autovoice.server.contracts.BusinessDialogue.NONE);
    }

    public VoiceGatewayHandler voiceGatewayHandler(OnlineSpeechProvider online,
            TtsProvider tts, NluService nlu, SessionRegistry registry,
            AutovoiceProperties props, TelemetryRecorder recorder,
            com.autovoice.server.businesscatalog.NavigationRoutePreview routePreview,
            com.autovoice.server.contracts.BusinessDialogue businessDialogue) {
        return voiceGatewayHandler(online,tts,nlu,registry,props,recorder,routePreview,businessDialogue,null);
    }

    public VoiceGatewayHandler voiceGatewayHandler(OnlineSpeechProvider online,
            TtsProvider tts, NluService nlu, SessionRegistry registry,
            AutovoiceProperties props, TelemetryRecorder recorder,
            com.autovoice.server.businesscatalog.NavigationRoutePreview routePreview,
            com.autovoice.server.contracts.BusinessDialogue businessDialogue, NavigationTurnService turns) {
        return voiceGatewayHandler(online, tts, nlu, registry, props, recorder, routePreview, businessDialogue, turns, java.util.Optional.empty());
    }

    @Bean
    public VoiceGatewayHandler voiceGatewayHandler(OnlineSpeechProvider online,
            TtsProvider tts, NluService nlu, SessionRegistry registry,
            AutovoiceProperties props, TelemetryRecorder recorder,
            com.autovoice.server.businesscatalog.NavigationRoutePreview routePreview,
            com.autovoice.server.contracts.BusinessDialogue businessDialogue, NavigationTurnService turns,
            @org.springframework.beans.factory.annotation.Qualifier("classicRealtimeChat")
            java.util.Optional<com.autovoice.server.businesscatalog.speech.RealtimeChatProvider> classicRealtime) {
        var realtime = classicRealtime.orElse(null);
        System.getLogger(AppConfig.class.getName()).log(System.Logger.Level.INFO,
                "speech backend={0} classicRealtime={1} realtimeAvailable={2}",
                online.getClass().getSimpleName(), realtime != null,
                realtime != null || online instanceof com.autovoice.server.businesscatalog.speech.RealtimeChatProvider);
        AutovoiceProperties.Gateway g = props.gateway();
        long safetyTimeoutMs = Math.max(
                props.arbitration().safetyTimeoutMs(), online.minimumTurnTimeoutMs());
        var builder = com.autovoice.server.gateway.GatewayOptions.builder()
                .safetyTimeoutMs(safetyTimeoutMs)
                .nluGraceMs(props.arbitration().nluGraceMs())
                .turnTerminalEnabled(g.turnTerminalEnabled())
                .authEnabled(g.authEnabled())
                .authDevices(inviteAccess == null ? g.authDevicesMap() : java.util.Map.of())
                .maxConnections(g.maxConnections())
                .maxAudioBytes(g.maxAudioBytes())
                .recorder(recorder)

                .realtimeChatProvider(realtime)
                .navigationTurns(turns)
                .connectionQuota(new com.autovoice.server.gateway.ConnectionQuota(g.maxConnectionsPerDevice()))
                .helloDeadlineMs(g.helloDeadlineMs())
                .drainTimeoutMs(g.drainTimeoutMs())
                .routePreview(routePreview)
                .businessDialogue(businessDialogue);
        if (inviteAccess != null) builder.voiceAccess(inviteAccess.getObject());
        return new VoiceGatewayHandler(online, tts, nlu, registry, builder.build());
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AppConfig.class);
}
